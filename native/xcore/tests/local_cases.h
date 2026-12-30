// W3-G native local decoder tests: deterministic fixtures in local_fixtures.h, no external binaries/downloads.
// Covers: test_local_wav_flac_mp3, test_local_adts_index, test_ogg_opus_timeline, test_ogg_vorbis_gate,
// test_local_handoff_and_delete.
#pragma once

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

#include "../src/adts_index.h"
#include "../src/aac_mf_decoder.h"
#include "../src/engine.h"
#include "../src/local_decoder.h"
#include "../src/media_probe.h"
#include "../src/ogg_decoder.h"
#include "../src/pcm_convert.h"
#include "../src/track.h"
#include "local_fixtures.h"

#if defined(_WIN32)
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

static bool full_rig_required();
static void report_skip_or_fail_suite(const char* name);
static bool verify_required_capabilities(const char* context);

namespace localtest {

inline double rms(const std::vector<int16_t>& pcm) {
    if (pcm.empty()) return 0.0;
    double sum = 0.0;
    for (int16_t v : pcm) sum += static_cast<double>(v) * v;
    return std::sqrt(sum / static_cast<double>(pcm.size()));
}
// Full-precision SNR for an aligned stereo window: signal RMS from the reference window and error RMS from
// (got - reference). No rounding or minimum-sample tolerance: >= 60 dB requires err_rms <= sig_rms / 1000.
struct WindowSnr {
    double signal_rms = 0.0;
    double error_rms = 0.0;
    bool valid = false;
};
inline WindowSnr aligned_window_snr(const std::vector<int16_t>& got, size_t got_off,
                                    const std::vector<int16_t>& ref, size_t ref_off, size_t frames) {
    WindowSnr out;
    if (frames == 0 || (got_off + frames) * 2 > got.size() || (ref_off + frames) * 2 > ref.size()) return out;
    double sig_sum = 0.0;
    double err_sum = 0.0;
    const size_t samples = frames * 2;  // stereo interleaved samples
    for (size_t i = 0; i < samples; ++i) {
        const double r = static_cast<double>(ref[ref_off * 2 + i]);
        const double g = static_cast<double>(got[got_off * 2 + i]);
        const double d = g - r;
        sig_sum += r * r;
        err_sum += d * d;
    }
    out.signal_rms = std::sqrt(sig_sum / static_cast<double>(samples));
    out.error_rms = std::sqrt(err_sum / static_cast<double>(samples));
    out.valid = true;
    return out;
}
inline bool snr_at_least_60db(const WindowSnr& s) {
    return s.valid && s.signal_rms > 0.0 && s.error_rms <= s.signal_rms * 1e-3;
}
// Explicit silence / non-silence checks (never infer audio presence from a count/energy-free comparison).
inline bool pcm_is_silent(const std::vector<int16_t>& pcm, size_t off_frames, size_t frames) {
    if ((off_frames + frames) * 2 > pcm.size()) return false;
    for (size_t i = 0; i < frames * 2; ++i) {
        if (pcm[off_frames * 2 + i] != 0) return false;
    }
    return true;
}
inline double window_rms(const std::vector<int16_t>& pcm, size_t off_frames, size_t frames) {
    if (frames == 0 || (off_frames + frames) * 2 > pcm.size()) return 0.0;
    double sum = 0.0;
    for (size_t i = 0; i < frames * 2; ++i) {
        const double v = static_cast<double>(pcm[off_frames * 2 + i]);
        sum += v * v;
    }
    return std::sqrt(sum / static_cast<double>(frames * 2));
}
inline bool channels_non_silent(const std::vector<int16_t>& pcm, size_t off_frames, size_t frames,
                                double min_rms = 1.0) {
    if (frames == 0 || (off_frames + frames) * 2 > pcm.size()) return false;
    double l = 0.0, r = 0.0;
    for (size_t i = 0; i < frames; ++i) {
        const double lv = static_cast<double>(pcm[(off_frames + i) * 2]);
        const double rv = static_cast<double>(pcm[(off_frames + i) * 2 + 1]);
        l += lv * lv;
        r += rv * rv;
    }
    const double denom = static_cast<double>(frames);
    return std::sqrt(l / denom) >= min_rms && std::sqrt(r / denom) >= min_rms;
}

#if defined(_WIN32)
struct TempDir {
    std::wstring path;
    bool ok = false;
    TempDir() {
        wchar_t base[MAX_PATH];
        const DWORD n = GetTempPathW(MAX_PATH, base);
        if (n == 0 || n >= MAX_PATH) return;
        static std::atomic<int> counter{0};
        for (int i = 0; i < 200; ++i) {
            std::wstring d = std::wstring(base) + L"xmusic-w3g-" + std::to_wstring(GetCurrentProcessId()) + L"-" +
                             std::to_wstring(++counter);
            if (CreateDirectoryW(d.c_str(), nullptr)) {
                path = d;
                ok = true;
                return;
            }
            if (GetLastError() != ERROR_ALREADY_EXISTS) return;
        }
    }
    std::wstring file(const wchar_t* name) const { return path + L"\\" + name; }
    void cleanup() {
        if (!ok) return;
        WIN32_FIND_DATAW fd{};
        HANDLE h = FindFirstFileW((path + L"\\*").c_str(), &fd);
        if (h != INVALID_HANDLE_VALUE) {
            do {
                if (wcscmp(fd.cFileName, L".") != 0 && wcscmp(fd.cFileName, L"..") != 0) {
                    DeleteFileW((path + L"\\" + fd.cFileName).c_str());
                }
            } while (FindNextFileW(h, &fd));
            FindClose(h);
        }
        RemoveDirectoryW(path.c_str());
        ok = false;
    }
    ~TempDir() { cleanup(); }
};
// A named-pipe client handle opened FILE_FLAG_OVERLAPPED with no server data: ReadFile returns
// ERROR_IO_PENDING genuinely and stays kernel-pending until CancelIoEx/completion.
struct PendingPipe {
    HANDLE server = INVALID_HANDLE_VALUE;
    HANDLE client = INVALID_HANDLE_VALUE;
    bool ok = false;
    PendingPipe() {
        static std::atomic<int> counter{0};
        const std::wstring name = L"\\\\.\\pipe\\xmusic-w3g-pending-" +
                                  std::to_wstring(GetCurrentProcessId()) + L"-" +
                                  std::to_wstring(++counter);
        server = CreateNamedPipeW(name.c_str(), PIPE_ACCESS_OUTBOUND | FILE_FLAG_OVERLAPPED,
                                  PIPE_TYPE_BYTE | PIPE_READMODE_BYTE | PIPE_WAIT, 1, 4096, 4096, 0, nullptr);
        if (server == INVALID_HANDLE_VALUE) return;
        client = CreateFileW(name.c_str(), GENERIC_READ, 0, nullptr, OPEN_EXISTING, FILE_FLAG_OVERLAPPED, nullptr);
        if (client == INVALID_HANDLE_VALUE) {
            CloseHandle(server);
            server = INVALID_HANDLE_VALUE;
            return;
        }
        ok = true;
    }
    void* read_handle() const { return ok ? static_cast<void*>(client) : nullptr; }
    // Complete a suppressed CancelIoEx pending read by closing the pipe's write side (kernel later
    // completes the client ReadFile with ERROR_BROKEN_PIPE and signals its event).
    bool complete_pending() {
        if (server == INVALID_HANDLE_VALUE) return false;
        CloseHandle(server);
        server = INVALID_HANDLE_VALUE;
        return true;
    }
    ~PendingPipe() {
        if (client != INVALID_HANDLE_VALUE) CloseHandle(client);
        if (server != INVALID_HANDLE_VALUE) CloseHandle(server);
    }
};

inline bool write_bytes(const std::wstring& path, const localmedia::Bytes& b) {
    HANDLE h = CreateFileW(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return false;
    size_t off = 0;
    bool ok = true;
    while (off < b.size()) {
        const DWORD want = static_cast<DWORD>(std::min<size_t>(b.size() - off, 1u << 20));
        DWORD got = 0;
        if (!WriteFile(h, b.data() + off, want, &got, nullptr) || got != want) {
            ok = false;
            break;
        }
        off += got;
    }
    CloseHandle(h);
    return ok;
}
inline bool read_bytes(const std::wstring& path, localmedia::Bytes* out) {
    HANDLE h = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL,
                           nullptr);
    if (h == INVALID_HANDLE_VALUE) return false;
    LARGE_INTEGER sz{};
    if (!GetFileSizeEx(h, &sz) || sz.QuadPart <= 0 || sz.QuadPart > (128ll << 20)) {
        CloseHandle(h);
        return false;
    }
    out->resize(static_cast<size_t>(sz.QuadPart));
    size_t off = 0;
    bool ok = true;
    while (off < out->size()) {
        const DWORD want = static_cast<DWORD>(std::min<size_t>(out->size() - off, 1u << 20));
        DWORD got = 0;
        if (!ReadFile(h, out->data() + off, want, &got, nullptr) || got != want) {
            ok = false;
            break;
        }
        off += got;
    }
    CloseHandle(h);
    return ok;
}

// ---- Active-EQ gapless harness (G16) ----
inline std::vector<float> active_eq_taps(bool identity) {
    std::vector<float> taps(64, 0.f);
    if (identity) {
        taps[0] = 1.f;
        return taps;
    }
    std::vector<double> hs(64, 0.0);
    double sum = 0.0;
    for (int i = 0; i < 64; ++i) {
        const double x = (static_cast<double>(i) - 31.5) / 5.0;
        hs[static_cast<size_t>(i)] = std::exp(-0.5 * x * x) * std::cos(0.55 * (static_cast<double>(i) - 31.5));
        sum += hs[static_cast<size_t>(i)];
    }
    for (int i = 0; i < 64; ++i) taps[static_cast<size_t>(i)] = static_cast<float>(hs[static_cast<size_t>(i)] / sum);
    return taps;
}

// Renders exactly one 2048-frame mixer block while serializing the EQ worker with its test gate: the block
// processed during this step is published only after render() returns, so every step consumes exactly the
// previous processed block (deterministic pipeline pacing, no worker-scheduling jitter).
inline bool active_eq_step(xc::Engine& e, std::vector<float>& out) {
    constexpr int kBlock = 2048;
    out.resize(static_cast<size_t>(kBlock) * 2);
    e.test_eq_block_mode(1);
    const uint64_t before = e.test_eq_blocks_published();
    e.render(out.data(), static_cast<uint32_t>(kBlock));
    if (!e.test_eq_wait_blocked(5000)) {
        e.test_eq_block_mode(0);
        return false;
    }
    e.test_eq_release_block();
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    int spin = 0;
    while (e.test_eq_blocks_published() == before) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        if (spin++ < 500) std::this_thread::yield();
        else std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}

// Full active-EQ gapless test: deterministic wet-path readiness, measured pipeline delay via a marker,
// continuously processed concatenated reference with the same FIR, drained wet tail, exact boundary samples
// and no stale output after explicit replacement/seek.
inline void run_active_eq_case(xc::Engine& e, const std::shared_ptr<xc::Track>& first,
                               const std::shared_ptr<xc::Track>& second, int64_t firstLen, int64_t secondLen,
                               const std::vector<int16_t>& ref1, const std::vector<int16_t>& ref2,
                               const std::vector<float>& taps, const char* label) {
    using namespace xc;
    CHECK(first != nullptr && second != nullptr);
    CHECK(static_cast<int64_t>(ref1.size()) == firstLen * 2);
    CHECK(static_cast<int64_t>(ref2.size()) == secondLen * 2);
    CHECK(taps.size() >= 64 && EqFir::valid_ir(taps.data(), static_cast<int32_t>(taps.size())));
    xc_event ev{};
    while (e.poll_event(&ev)) {
    }
    const uint64_t cfg_ack_before = e.test_eq_config_acks();
    CHECK(e.set_eq_ir(taps.data(), static_cast<int32_t>(taps.size())) == XC_OK);
    // Deterministic configuration boundary acknowledgement: the EQ worker has adopted the enabled FIR and
    // entered the pushing pipeline before the first block is submitted (no bypass-consumed first block).
    CHECK(e.test_eq_wait_config_ack(cfg_ack_before + 1, 5000));
    CHECK(e.test_eq_worker_active());
    std::vector<float> out;
    bool routed = false;
    for (int i = 0; i < 64; ++i) {
        CHECK(active_eq_step(e, out));
        if (e.test_eq_routed() && e.test_eq_worker_active()) {
            routed = true;
            break;
        }
    }
    CHECK(routed);
    while (e.poll_event(&ev)) {
    }
    e.set_track(first, 0);
    e.set_next(second);
    CHECK(e.play(0) == XC_OK);

    const int64_t total = firstLen + secondLen;
    const int32_t tapCount = static_cast<int32_t>(taps.size());
    const int64_t tailFrames = static_cast<int64_t>(tapCount) + 64;
    const int64_t wanted = total + tailFrames + 2048;
    const int blocks = static_cast<int>((wanted + 2047) / 2048);
    CHECK(blocks > 4);
    // Independently concatenate the sequential decoded PCM at full gain (the comparison window starts past
    // the 15 ms fade-in plus FIR history, so the fade envelope cannot influence it).
    std::vector<float> dry(static_cast<size_t>(blocks) * 2048 * 2, 0.f);
    const float scale = 1.f / 32768.f;
    for (int64_t i = 0; i < firstLen; ++i) {
        dry[static_cast<size_t>(i) * 2] = static_cast<float>(ref1[static_cast<size_t>(i) * 2]) * scale;
        dry[static_cast<size_t>(i) * 2 + 1] = static_cast<float>(ref1[static_cast<size_t>(i) * 2 + 1]) * scale;
    }
    for (int64_t i = 0; i < secondLen; ++i) {
        const int64_t j = firstLen + i;
        dry[static_cast<size_t>(j) * 2] = static_cast<float>(ref2[static_cast<size_t>(i) * 2]) * scale;
        dry[static_cast<size_t>(j) * 2 + 1] = static_cast<float>(ref2[static_cast<size_t>(i) * 2 + 1]) * scale;
    }
    EqFir reference_fir;
    CHECK(reference_fir.set_ir(taps.data(), tapCount, 48000));
    reference_fir.reset();  // collapse the initial crossfade to the target FIR, matching the gen reset
    std::vector<float> reference(dry.size(), 0.f);
    for (int b = 0; b < blocks; ++b) {
        reference_fir.process_block(dry.data() + static_cast<size_t>(b) * 2048 * 2,
                                    reference.data() + static_cast<size_t>(b) * 2048 * 2);
    }

    std::vector<float> rendered;
    rendered.reserve(static_cast<size_t>(blocks + 1) * 2048 * 2);
    int changed = 0, ended = 0;
    int64_t changed_id = 0, ended_id = 0;
    int changed_step = -1, ended_step = -1;
    for (int step = 0; step <= blocks; ++step) {
        CHECK(active_eq_step(e, out));
        rendered.insert(rendered.end(), out.begin(), out.end());
        while (e.poll_event(&ev)) {
            if (ev.type == XC_EV_TRACK_CHANGED) {
                ++changed;
                changed_id = ev.track_id;
                if (changed_step < 0) changed_step = step;
            } else if (ev.type == XC_EV_TRACK_ENDED) {
                ++ended;
                ended_id = ev.track_id;
                if (ended_step < 0) ended_step = step;
            }
        }
    }
    CHECK(changed == 1 && changed_id == second->id);
    CHECK(ended == 1 && ended_id == second->id);
    CHECK(changed_step >= 0 && ended_step >= changed_step);
    CHECK(e.test_eq_worker_active());

    const size_t renderedFrames = rendered.size() / 2;
    const size_t refFrames = reference.size() / 2;
    size_t marker_hi = refFrames;
    if (marker_hi > static_cast<size_t>(firstLen)) marker_hi = static_cast<size_t>(firstLen);
    if (marker_hi > 3600) marker_hi = 3600;
    const size_t marker_lo = std::min<size_t>(1200, marker_hi);
    size_t marker = marker_lo;
    float marker_peak = 0.f;
    for (size_t i = marker_lo; i < marker_hi; ++i) {
        const float p = std::max(std::fabs(reference[i * 2]), std::fabs(reference[i * 2 + 1]));
        if (p > marker_peak) {
            marker_peak = p;
            marker = i;
        }
    }
    CHECK(marker_peak > 0.001f);
    // Measure the actual pipeline delay against an isolated reference marker instead of assuming a latency.
    const int64_t win_lo = static_cast<int64_t>(marker) - 96;
    const int64_t win_hi = static_cast<int64_t>(marker) + 96;
    int best_delay = -1;
    double best_err = 1e30;
    for (int d = 0; d <= 8192; ++d) {
        if (win_lo + d < 0 || win_hi + d >= static_cast<int64_t>(renderedFrames)) continue;
        double err = 0.0;
        for (int64_t i = win_lo; i < win_hi; ++i) {
            const size_t q = static_cast<size_t>(i) * 2;
            const size_t r = static_cast<size_t>(i + d) * 2;
            err += std::fabs(static_cast<double>(rendered[r]) - static_cast<double>(reference[q]));
            err += std::fabs(static_cast<double>(rendered[r + 1]) - static_cast<double>(reference[q + 1]));
        }
        if (err < best_err) {
            best_err = err;
            best_delay = d;
        }
    }
    CHECK(best_delay >= 0);
    CHECK(best_err < 1e-3);

    // Compare every sample from after the fade-in plus FIR history through the complete wet tail:
    // concatenated sequential PCM -> continuously processed FIR at the measured latency, no gap/dup at the
    // gapless boundary, exact change/end events, drained tail.
    const int64_t start_compare = 720 + static_cast<int64_t>(tapCount);
    const int64_t end_compare = total + static_cast<int64_t>(tapCount);
    CHECK(end_compare + best_delay < static_cast<int64_t>(renderedFrames));
    size_t mismatches = 0;
    float max_err = 0.f;
    for (int64_t i = start_compare; i <= end_compare; ++i) {
        const size_t q = static_cast<size_t>(i) * 2;
        const size_t r = static_cast<size_t>(i + best_delay) * 2;
        for (int ch = 0; ch < 2; ++ch) {
            const float e_abs = std::fabs(rendered[r + ch] - reference[q + ch]);
            if (e_abs > max_err) max_err = e_abs;
            if (e_abs > 5e-5f) {
                if (mismatches < 4) {
                    std::printf("  active EQ mismatch %s input=%lld got=%.7f want=%.7f delay=%d\n", label,
                                (long long)i, rendered[r + ch], reference[q + ch], best_delay);
                }
                ++mismatches;
            }
        }
    }
    if (mismatches != 0 || max_err > 5e-5f) {
        std::printf("  active EQ %s mismatches=%zu max_err=%.6g delay=%d\n", label, mismatches,
                    static_cast<double>(max_err), best_delay);
    }
    CHECK(mismatches == 0);
    // Explicit boundary check: the exact first samples of the promoted second track are present (no
    // missing/duplicated samples at the splice).
    for (int64_t i = firstLen - 4; i <= firstLen + 4; ++i) {
        const size_t q = static_cast<size_t>(i) * 2;
        const size_t r = static_cast<size_t>(i + best_delay) * 2;
        CHECK(std::fabs(rendered[r] - reference[q]) <= 5e-5f);
        CHECK(std::fabs(rendered[r + 1] - reference[q + 1]) <= 5e-5f);
    }
    // Last captured reference block is fully drained (all wet tail and silence already emitted).
    for (size_t i = renderedFrames - 2048; i < renderedFrames; ++i) {
        CHECK(std::fabs(rendered[i * 2]) < 1e-5f && std::fabs(rendered[i * 2 + 1]) < 1e-5f);
    }
    // Explicit replacement and explicit seek reset the EQ generation: the first block after each is the
    // pipeline-latency silence, never stale audio from the previous generation.
    e.set_track(first, 0);
    CHECK(e.play(0) == XC_OK);
    CHECK(active_eq_step(e, out));
    for (float v : out) CHECK(std::fabs(v) < 1e-6f);
    CHECK(e.seek(0) == XC_OK);
    CHECK(active_eq_step(e, out));
    for (float v : out) CHECK(std::fabs(v) < 1e-6f);
    e.stop();
}

// Decodes a prepared/fully-fed track on the test thread and returns its exact PCM reference.
inline void decode_track_fully(xc::Track& t, int64_t* len_out, std::vector<int16_t>* pcm_out) {
    xc_track_info ti{};
    for (int i = 0; i < 20000; ++i) {
        t.info(&ti);
        if (ti.header_ready || ti.error != 0) break;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    CHECK(ti.header_ready == 1 && ti.error == 0);
    const int64_t target = ti.duration_samples;
    CHECK(target > 0);
    for (int i = 0; i < 20000 && t.orig.first_missing(0, target) < target; ++i) {
        const int64_t miss = t.orig.first_missing(0, target);
        if (!t.decode_some(0, target, 64, nullptr) && t.orig.first_missing(0, target) == miss) break;
    }
    // WebM exact presentation end may be lower than the header duration estimate; use the published exact
    // length once the final packet has been decoded (matches what the gapless mixer will promote on).
    t.info(&ti);
    const int64_t len = ti.duration_samples;
    CHECK(len > 0);
    CHECK(t.orig.first_missing(0, len) == len);
    pcm_out->assign(static_cast<size_t>(len) * 2, 0);
    CHECK(t.orig_read(0, pcm_out->data(), static_cast<size_t>(len)) == static_cast<size_t>(len));
    *len_out = len;
}
#endif

inline int probe_path(const std::wstring& path, int64_t size, xc_media_probe* out) {
#if defined(_WIN32)
    if (out) std::memset(out, 0, sizeof(*out));
    return xc_probe_cached_audio(path.c_str(), size, out);
#else
    (void)path;
    (void)size;
    (void)out;
    return 4;
#endif
}

inline size_t decode_all(xc::LocalDecoder& dec, int64_t length, std::vector<int16_t>* pcm_out) {
    if (pcm_out) pcm_out->clear();
    if (dec.seek(0) != xc::LocalStatus::Ok) return 0;
    std::vector<int16_t> buf(4096 * 2);
    size_t total = 0;
    while (static_cast<int64_t>(total) < length) {
        const size_t want = static_cast<size_t>(
            std::min<int64_t>(4096, length - static_cast<int64_t>(total)));
        size_t produced = 0;
        const xc::LocalStatus st = dec.read(buf.data(), want, &produced);
        if (st != xc::LocalStatus::Ok || produced == 0) break;
        if (pcm_out) pcm_out->insert(pcm_out->end(), buf.begin(), buf.begin() + static_cast<std::ptrdiff_t>(produced * 2));
        total += produced;
    }
    return total;
}

// Recomputes the CRC of a fixture Ogg page after mutating header/body fields in place.
inline void ogg_refresh_crc(localmedia::Bytes& bytes, size_t page_off) {
    const int nsegs = bytes[page_off + 26];
    size_t body = 0;
    for (int i = 0; i < nsegs; ++i) body += bytes[page_off + 27 + i];
    const size_t total = 27 + static_cast<size_t>(nsegs) + body;
    bytes[page_off + 22] = bytes[page_off + 23] = bytes[page_off + 24] = bytes[page_off + 25] = 0;
    const uint32_t crc = localmedia::crc32_ogg(bytes.data() + page_off, total);
    bytes[page_off + 22] = static_cast<uint8_t>(crc & 0xFF);
    bytes[page_off + 23] = static_cast<uint8_t>((crc >> 8) & 0xFF);
    bytes[page_off + 24] = static_cast<uint8_t>((crc >> 16) & 0xFF);
    bytes[page_off + 25] = static_cast<uint8_t>((crc >> 24) & 0xFF);
}
inline std::vector<size_t> ogg_page_offsets(const localmedia::Bytes& bytes) {
    std::vector<size_t> offs;
    size_t pos = 0;
    while (pos + 27 <= bytes.size() && std::memcmp(bytes.data() + pos, "OggS", 4) == 0) {
        offs.push_back(pos);
        const int nsegs = bytes[pos + 26];
        if (pos + 27 + static_cast<size_t>(nsegs) > bytes.size()) break;
        size_t body = 0;
        for (int i = 0; i < nsegs; ++i) body += bytes[pos + 27 + i];
        pos += 27 + static_cast<size_t>(nsegs) + body;
    }
    return offs;
}

inline bool wait_ready(xc_track* t, xc_track_info* out, int timeout_ms = 15000) {
    for (int i = 0; i < timeout_ms; ++i) {
        if (xc_track_info_get(t, out) != XC_OK) return false;
        if (out->header_ready || out->error != 0) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return false;
}

}  // namespace localtest

// =====================================================================================================
static void test_local_wav_flac_mp3() {
#if defined(_WIN32)
    using namespace xc;
    using namespace localmedia;
    using namespace localtest;
    CHECK(verify_required_capabilities("local WAV/FLAC/MP3 gate"));
    const uint32_t mask = xc_decoder_mask();
    CHECK((mask & static_cast<uint32_t>(kDecoderWav)) != 0);
    CHECK((mask & static_cast<uint32_t>(kDecoderFlac)) != 0);
    CHECK((mask & static_cast<uint32_t>(kDecoderMp3)) != 0);
    // G1: each miniaudio backend bit is derived from its own fresh forced-format decode probe and can be
    // withdrawn independently without disturbing other local bits (including Vorbis).
    {
        const uint32_t baseline = mask;
        const int kinds[] = {kDecoderWav, kDecoderFlac, kDecoderMp3};
        for (int k : kinds) {
            local_test::set_miniaudio_backend_failure(k, true);
            const uint32_t m = xc_decoder_mask();
            CHECK((m & static_cast<uint32_t>(k)) == 0);
            CHECK((m & ~static_cast<uint32_t>(k)) == (baseline & ~static_cast<uint32_t>(k)));
            local_test::set_miniaudio_backend_failure(k, false);
            CHECK(xc_decoder_mask() == baseline);
        }
    }
    TempDir tmp;
    CHECK(tmp.ok);
    if (!tmp.ok) return;

    // ---- WAV 44.1 kHz mono (5 s + partial frame count, off-grid end) ----
    const int wframes = 44100 * 5 + 317;
    const int64_t wframes48 = floor_frames48(wframes, 44100);
    {
        auto pcm = gen_pcm(1, 44100, wframes);
        Bytes wav = build_wav(pcm.data(), 1, 44100, wframes, 16, 1);
        const std::wstring path = tmp.file(L"mono44.wav");
        CHECK(write_bytes(path, wav));
        LocalReader reader;
        CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(wav.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(reader, kDecoderWav) == LocalStatus::Ok);
        if (dec.kind() == kDecoderWav) {
            CHECK(dec.rate() == 44100);
            CHECK(dec.channels() == 1);
            CHECK(dec.length_frames48() == wframes48);
            CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
            std::vector<int16_t> decoded;
            CHECK(static_cast<int64_t>(decode_all(dec, wframes48, &decoded)) == wframes48);
            CHECK(decoded.size() == static_cast<size_t>(wframes48) * 2);
            int nonzero = 0;
            for (int16_t v : decoded) nonzero += v != 0 ? 1 : 0;
            CHECK(nonzero > 1000);
            // Seek forward/backward and read the exact end interval.
            CHECK(dec.seek(wframes48 / 2 + 17) == LocalStatus::Ok);
            size_t produced = 0;
            int16_t blockbuf[960 * 2];
            CHECK(dec.read(blockbuf, 960, &produced) == LocalStatus::Ok && produced == 960);
            CHECK(dec.seek(0) == LocalStatus::Ok);
            produced = 0;
            CHECK(dec.read(blockbuf, 960, &produced) == LocalStatus::Ok && produced == 960);
            CHECK(std::memcmp(blockbuf, decoded.data(), 960 * 2 * sizeof(int16_t)) == 0);
            const int64_t tail_start = wframes48 - 960;
            CHECK(dec.seek(tail_start) == LocalStatus::Ok);
            produced = 0;
            CHECK(dec.read(blockbuf, 960, &produced) == LocalStatus::Ok && produced == 960);
            int tail_nonzero = 0;
            for (int i = 0; i < 960 * 2; ++i) tail_nonzero += blockbuf[i] != 0 ? 1 : 0;
            CHECK(tail_nonzero > 20);
            produced = 777;
            CHECK(dec.read(blockbuf, 16, &produced) == LocalStatus::Eof && produced == 0);
        }
        xc_media_probe probe{};
        CHECK(probe_path(path, static_cast<int64_t>(wav.size()), &probe) == kProbeOk);
        CHECK(probe.kind == kDecoderWav && probe.rate == 44100 && probe.channels == 1 &&
              probe.frames48 == wframes48);
        // Wrong kind is rejected, never retried as another container.
        LocalDecoder wrong;
        CHECK(wrong.open(reader, kDecoderFlac) == LocalStatus::Invalid);
    }

    // ---- WAV accepted formats: PCM 8/16/24/32, float32, mono/stereo, 48 kHz and 44.1 kHz ----
    {
        struct Variant { int bits; int tag; int ch; int rate; };
        const Variant variants[] = {{8, 1, 1, 48000}, {16, 1, 2, 48000}, {24, 1, 2, 48000},
                                    {32, 1, 1, 44100}, {32, 3, 2, 48000}, {32, 3, 1, 44100}};
        for (const Variant& v : variants) {
            const int frames = (v.rate == 48000 ? 48000 : 44100) * 2 + 111;
            auto pcm = gen_pcm(v.ch, v.rate, frames);
            Bytes wav = build_wav(pcm.data(), v.ch, v.rate, frames, v.bits, v.tag);
            const std::wstring path = tmp.file(L"variant.wav");
            CHECK(write_bytes(path, wav));
            LocalReader reader;
            CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(wav.size())) == LocalStatus::Ok);
            LocalDecoder dec;
            CHECK(dec.open(reader, kDecoderWav) == LocalStatus::Ok);
            const int64_t expect = floor_frames48(frames, v.rate);
            CHECK(dec.length_frames48() == expect);
            CHECK(dec.rate() == v.rate && dec.channels() == v.ch);
            CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
            if (v.rate == 48000 && v.bits == 16 && v.tag == 1) {
                // 48 kHz stereo 16-bit is a direct passthrough: exact sample identity.
                std::vector<int16_t> decoded;
                CHECK(static_cast<int64_t>(decode_all(dec, expect, &decoded)) == expect);
                CHECK(decoded.size() == pcm.size());
                size_t diff = 0;
                for (size_t i = 0; i < std::min(decoded.size(), pcm.size()); ++i) {
                    diff += static_cast<size_t>(std::abs(static_cast<int>(decoded[i]) - static_cast<int>(pcm[i])));
                }
                CHECK(diff == 0);
            }
            xc_media_probe probe{};
            CHECK(probe_path(path, static_cast<int64_t>(wav.size()), &probe) == kProbeOk);
            CHECK(probe.kind == kDecoderWav && probe.rate == v.rate && probe.channels == v.ch &&
                  probe.frames48 == expect);
        }
        // Reject non-PCM/float codec tag, truncated data and bad alignment.
        {
            const int frames = 44100;
            auto pcm = gen_pcm(1, 44100, frames);
            Bytes wav = build_wav(pcm.data(), 1, 44100, frames, 16, 1);
            Bytes alaw = wav;
            alaw[20] = 6;
            alaw[21] = 0;
            const std::wstring p1 = tmp.file(L"alaw.wav");
            CHECK(write_bytes(p1, alaw));
            LocalReader r1;
            CHECK(r1.open_private(p1.c_str(), static_cast<int64_t>(alaw.size())) == LocalStatus::Ok);
            LocalDecoder d1;
            CHECK(d1.open(r1, kDecoderWav) == LocalStatus::Unsupported);
            Bytes trunc = wav;
            trunc.pop_back();
            const std::wstring p2 = tmp.file(L"trunc.wav");
            CHECK(write_bytes(p2, trunc));
            LocalReader r2;
            CHECK(r2.open_private(p2.c_str(), static_cast<int64_t>(trunc.size())) == LocalStatus::Ok);
            LocalDecoder d2;
            CHECK(d2.open(r2, kDecoderWav) == LocalStatus::Invalid);
            xc_media_probe pb{};
            CHECK(probe_path(p2, static_cast<int64_t>(trunc.size()), &pb) == kProbeInvalid);
        }
    }

    // ---- G5: injected read failure after successful open keeps its I/O cause (never becomes format/EOF) ----
    {
        const int frames = 4800;
        auto pcm = gen_pcm(1, 48000, frames);
        Bytes wav = build_wav(pcm.data(), 1, 48000, frames, 16, 1);
        const std::wstring path = tmp.file(L"readfail.wav");
        CHECK(write_bytes(path, wav));
        {
            LocalReader reader;
            CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(wav.size())) == LocalStatus::Ok);
            local_test::fail_next_read_after_open(true);
            LocalDecoder dec;
            CHECK(dec.open(reader, kDecoderWav) == LocalStatus::Ok);  // open succeeds
            CHECK(local_validate_decoder(dec) == LocalStatus::Io);     // next backend read fails as I/O
        }
        // Probe maps the same injected post-open read failure to its I/O code (JNI forwards this value 4).
        local_test::fail_next_read_after_open(true);
        xc_media_probe pb{};
        CHECK(probe_path(path, static_cast<int64_t>(wav.size()), &pb) == kProbeIo);
        CHECK(pb.kind == 0);
        // Track preparation publishes the typed XC_ERR_IO (-5) cause exposed through JNI trackErrorCode.
        {
            xc_engine* xe = xc_engine_create(48000, 0);
            CHECK(xe != nullptr);
            if (xe) {
                local_test::fail_next_read_after_open(true);
                xc_track* tr = xc_track_create_cached(xe, path.c_str(), static_cast<int64_t>(wav.size()),
                                                      kDecoderWav);
                CHECK(tr != nullptr);
                if (tr) {
                    xc_track_info ti{};
                    CHECK(wait_ready(tr, &ti));
                    CHECK(ti.header_ready == 0 && ti.error == XC_ERR_IO);
                    xc_track_release(tr);
                }
                xc_engine_destroy(xe);
            }
        }
        // No stale injected failure remains: the same file probes successfully afterwards.
        CHECK(probe_path(path, static_cast<int64_t>(wav.size()), &pb) == kProbeOk);
        // G5: allocation failures during miniaudio decoder init are preserved as runtime missing, never format.
        {
            LocalReader rr;
            CHECK(rr.open_private(path.c_str(), static_cast<int64_t>(wav.size())) == LocalStatus::Ok);
            local_test::fail_next_miniaudio_alloc(true);
            LocalDecoder dd;
            CHECK(dd.open(rr, kDecoderWav) == LocalStatus::Runtime);
        }
        local_test::fail_next_miniaudio_alloc(true);
        xc_media_probe pb_oom{};
        CHECK(probe_path(path, static_cast<int64_t>(wav.size()), &pb_oom) == kProbeRuntimeMissing);
        CHECK(pb_oom.kind == 0);
        {
            xc_engine* xe = xc_engine_create(48000, 0);
            CHECK(xe != nullptr);
            if (xe) {
                local_test::fail_next_miniaudio_alloc(true);
                xc_track* tr = xc_track_create_cached(xe, path.c_str(), static_cast<int64_t>(wav.size()),
                                                      kDecoderWav);
                CHECK(tr != nullptr);
                if (tr) {
                    xc_track_info ti{};
                    CHECK(wait_ready(tr, &ti));
                    CHECK(ti.header_ready == 0 && ti.error == XC_ERR_STATE);
                    xc_track_release(tr);
                }
                xc_engine_destroy(xe);
            }
        }
        CHECK(probe_path(path, static_cast<int64_t>(wav.size()), &pb) == kProbeOk);
        // G5: MP3 init ignores seek-table generation failures in miniaudio; recorded allocation/read failures
        // must be inspected even when ma_decoder_init returns success, unwinding the successful init.
        {
            Mp3Fixture m = build_mp3(1, 48000, 48000, false, false, false, 0, 0, 0);
            CHECK(m.bytes.size() > 8192);
            const std::wstring mpath = tmp.file(L"seektable_fail.mp3");
            CHECK(write_bytes(mpath, m.bytes));
            {
                LocalReader r;
                CHECK(r.open_private(mpath.c_str(), static_cast<int64_t>(m.bytes.size())) == LocalStatus::Ok);
                LocalDecoder d;
                CHECK(d.open(r, kDecoderMp3) == LocalStatus::Ok);
            }
            local_test::reset_stats();
            int64_t hidden_before = local_test::miniaudio_hidden_failures();
            int alloc_hidden_call = 0;
            int saw_runtime = 0;
            for (int call = 1; call <= 10; ++call) {
                LocalReader r;
                CHECK(r.open_private(mpath.c_str(), static_cast<int64_t>(m.bytes.size())) == LocalStatus::Ok);
                local_test::fail_miniaudio_alloc_on_call(call);
                LocalDecoder d;
                const LocalStatus st = d.open(r, kDecoderMp3);
                local_test::fail_miniaudio_alloc_on_call(0);
                if (st == LocalStatus::Runtime) ++saw_runtime;
                else CHECK(st == LocalStatus::Ok);
                const int64_t now = local_test::miniaudio_hidden_failures();
                if (now > hidden_before) {
                    if (alloc_hidden_call == 0) alloc_hidden_call = call;
                    hidden_before = now;
                }
            }
            CHECK(saw_runtime >= 2);  // first-object allocation + ignored seek-table allocation
            CHECK(alloc_hidden_call > 0);
            if (alloc_hidden_call > 0) {
                local_test::fail_miniaudio_alloc_on_call(alloc_hidden_call);
                xc_media_probe pbmp3{};
                CHECK(probe_path(mpath, static_cast<int64_t>(m.bytes.size()), &pbmp3) == kProbeRuntimeMissing);
                CHECK(pbmp3.kind == 0);
                local_test::fail_miniaudio_alloc_on_call(0);
            }
            local_test::reset_stats();
            hidden_before = local_test::miniaudio_hidden_failures();
            int read_hidden_call = 0;
            int saw_io = 0;
            for (int call = 1; call <= 24; ++call) {
                LocalReader r;
                CHECK(r.open_private(mpath.c_str(), static_cast<int64_t>(m.bytes.size())) == LocalStatus::Ok);
                local_test::fail_miniaudio_read_on_call(call);
                LocalDecoder d;
                const LocalStatus st = d.open(r, kDecoderMp3);
                local_test::fail_miniaudio_read_on_call(0);
                if (st == LocalStatus::Io) ++saw_io;
                else CHECK(st == LocalStatus::Ok);
                const int64_t now = local_test::miniaudio_hidden_failures();
                if (now > hidden_before) {
                    if (read_hidden_call == 0) read_hidden_call = call;
                    hidden_before = now;
                }
            }
            CHECK(saw_io >= 1);
            CHECK(read_hidden_call > 0);
            if (read_hidden_call > 0) {
                local_test::fail_miniaudio_read_on_call(read_hidden_call);
                xc_media_probe pbmp3{};
                CHECK(probe_path(mpath, static_cast<int64_t>(m.bytes.size()), &pbmp3) == kProbeIo);
                CHECK(pbmp3.kind == 0);
                local_test::fail_miniaudio_read_on_call(0);
            }
            CHECK(local_test::active_readers() == 0);
        }
    }

    // ---- FLAC 24-bit mono 44.1 kHz (5 s + partial) and 16-bit stereo 48 kHz ----
    {
        const int frames = 44100 * 5 + 317;
        auto pcm = gen_pcm(1, 44100, frames);
        Bytes flac = build_flac(pcm.data(), 1, 44100, frames, 24);
        const std::wstring path = tmp.file(L"mono24.flac");
        CHECK(write_bytes(path, flac));
        const int64_t expect = floor_frames48(frames, 44100);
        LocalReader reader;
        CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(flac.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(reader, kDecoderFlac) == LocalStatus::Ok);
        CHECK(dec.kind() == kDecoderFlac && dec.rate() == 44100 && dec.channels() == 1);
        CHECK(dec.length_frames48() == expect);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        std::vector<int16_t> decoded;
        CHECK(static_cast<int64_t>(decode_all(dec, expect, &decoded)) == expect);
        CHECK(rms(decoded) > 10.0);
        xc_media_probe probe{};
        CHECK(probe_path(path, static_cast<int64_t>(flac.size()), &probe) == kProbeOk);
        CHECK(probe.kind == kDecoderFlac && probe.rate == 44100 && probe.channels == 1 && probe.frames48 == expect);
    }
    {
        const int frames = 48000 * 2 + 111;
        auto pcm = gen_pcm(2, 48000, frames);
        Bytes flac = build_flac(pcm.data(), 2, 48000, frames, 16);
        const std::wstring path = tmp.file(L"stereo48.flac");
        CHECK(write_bytes(path, flac));
        LocalReader reader;
        CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(flac.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(reader, kDecoderFlac) == LocalStatus::Ok);
        CHECK(dec.rate() == 48000 && dec.channels() == 2 && dec.length_frames48() == frames);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        std::vector<int16_t> decoded;
        CHECK(static_cast<int64_t>(decode_all(dec, frames, &decoded)) == frames);
        CHECK(decoded.size() == pcm.size());
        size_t diff = 0;
        for (size_t i = 0; i < std::min(decoded.size(), pcm.size()); ++i) {
            diff += static_cast<size_t>(std::abs(static_cast<int>(decoded[i]) - static_cast<int>(pcm[i])));
        }
        CHECK(diff == 0);
        // 8-bit FLAC is outside the accepted 16/24-bit set.
        Bytes bad = flac;
        // STREAMINFO starts at 4 ("fLaC") + 4 (block header) + 12; bps field bits 8..12 across si[12..13].
        bad[8 + 13] = static_cast<uint8_t>((bad[8 + 13] & 0x0F) | ((8 - 1) << 4));
        bad[8 + 12] = static_cast<uint8_t>(bad[8 + 12] & 0xFE);
        const std::wstring badp = tmp.file(L"bad8.flac");
        CHECK(write_bytes(badp, bad));
        LocalReader br;
        CHECK(br.open_private(badp.c_str(), static_cast<int64_t>(bad.size())) == LocalStatus::Ok);
        LocalDecoder bd;
        CHECK(bd.open(br, kDecoderFlac) == LocalStatus::Unsupported);
    }

    // ---- G8: source-rate decode + absolute-grid conversion matrix (sequential and seek PCM identical) ----
    {
        const int rates[] = {8000, 12000, 16000, 24000, 44100, 48000, 96000, 192000};
        for (int rate : rates) {
            const int frames = std::max(1024, rate / 8) + 37;  // 0.125 s + partial final block
            const int channels = (rate == 24000 || rate == 44100) ? 2 : 1;
            auto pcm = gen_pcm(channels, rate, frames);
            const int64_t expect = floor_frames48(frames, rate);
            // WAV
            Bytes wav = build_wav(pcm.data(), channels, rate, frames, 16, 1);
            const std::wstring wp = tmp.file(L"rate.wav");
            CHECK(write_bytes(wp, wav));
            {
                LocalReader r;
                CHECK(r.open_private(wp.c_str(), static_cast<int64_t>(wav.size())) == LocalStatus::Ok);
                LocalDecoder dec;
                CHECK(dec.open(r, kDecoderWav) == LocalStatus::Ok);
                CHECK(dec.rate() == rate && dec.channels() == channels);
                CHECK(dec.length_frames48() == expect);
                CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
                std::vector<int16_t> ref;
                CHECK(static_cast<int64_t>(decode_all(dec, expect, &ref)) == expect);
                CHECK(ref.size() == static_cast<size_t>(expect) * 2);
                CHECK(rms(ref) > 5.0);
                const int64_t seeks[] = {0, 17, expect / 3 + 3, expect > 960 ? expect - 960 : 0,
                                         expect > 240 ? expect - 240 : 0};
                for (int64_t pos : seeks) {
                    if (pos < 0 || pos >= expect) continue;
                    CHECK(dec.seek(pos) == LocalStatus::Ok);
                    const size_t n = static_cast<size_t>(std::min<int64_t>(960, expect - pos));
                    std::vector<int16_t> got(n * 2, 0);
                    size_t produced = 0;
                    CHECK(dec.read(got.data(), n, &produced) == LocalStatus::Ok && produced == n);
                    CHECK(std::memcmp(got.data(), ref.data() + static_cast<size_t>(pos) * 2,
                                      n * 2 * sizeof(int16_t)) == 0);
                }
                CHECK(dec.seek(expect) == LocalStatus::Ok);
                size_t produced = 3;
                int16_t one[2];
                CHECK(dec.read(one, 1, &produced) == LocalStatus::Eof && produced == 0);
                xc_media_probe pb{};
                CHECK(probe_path(wp, static_cast<int64_t>(wav.size()), &pb) == kProbeOk);
                CHECK(pb.kind == kDecoderWav && pb.rate == rate && pb.channels == channels && pb.frames48 == expect);
            }
            // FLAC verbatim at the same rate (mono for compact fixtures).
            {
                auto fpcm = gen_pcm(1, rate, frames);
                Bytes flac = build_flac(fpcm.data(), 1, rate, frames, 16);
                const std::wstring fp = tmp.file(L"rate.flac");
                CHECK(write_bytes(fp, flac));
                LocalReader r;
                CHECK(r.open_private(fp.c_str(), static_cast<int64_t>(flac.size())) == LocalStatus::Ok);
                LocalDecoder dec;
                CHECK(dec.open(r, kDecoderFlac) == LocalStatus::Ok);
                CHECK(dec.rate() == rate && dec.channels() == 1 && dec.length_frames48() == expect);
                CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
                std::vector<int16_t> ref;
                CHECK(static_cast<int64_t>(decode_all(dec, expect, &ref)) == expect);
                CHECK(rms(ref) > 5.0);
                const int64_t pos = expect / 2 + 11 < expect ? expect / 2 + 11 : 0;
                CHECK(dec.seek(pos) == LocalStatus::Ok);
                const size_t n = static_cast<size_t>(std::min<int64_t>(600, expect - pos));
                std::vector<int16_t> got(n * 2, 0);
                size_t produced = 0;
                CHECK(dec.read(got.data(), n, &produced) == LocalStatus::Ok && produced == n);
                CHECK(std::memcmp(got.data(), ref.data() + static_cast<size_t>(pos) * 2,
                                  n * 2 * sizeof(int16_t)) == 0);
                xc_media_probe pb{};
                CHECK(probe_path(fp, static_cast<int64_t>(flac.size()), &pb) == kProbeOk);
                CHECK(pb.kind == kDecoderFlac && pb.rate == rate && pb.channels == 1 && pb.frames48 == expect);
            }
        }
    }

    // ---- G9/G16: ffmpeg/LAME-encoded non-silent MP3 fixtures, real Xing trim, miscounted Xing, and
    // incomplete LAME extensions rejected rather than delegating different trim ownership ----
    {
        struct Mp3RealCase { const uint8_t* data; size_t size; int rate; int channels; int src_frames; const wchar_t* name; };
        const Mp3RealCase cases[] = {
            {kMp3Tone44Mono, kMp3Tone44MonoSize, 44100, 1, 11025, L"real44.mp3"},
            {kMp3Tone48Stereo, kMp3Tone48StereoSize, 48000, 2, 12000, L"real48.mp3"},
        };
        for (const auto& c : cases) {
            Bytes bytes(c.data, c.data + c.size);
            const std::wstring path = tmp.file(c.name);
            CHECK(write_bytes(path, bytes));
            LocalReader r;
            CHECK(r.open_private(path.c_str(), static_cast<int64_t>(bytes.size())) == LocalStatus::Ok);
            LocalDecoder dec;
            CHECK(dec.open(r, kDecoderMp3) == LocalStatus::Ok);
            CHECK(dec.kind() == kDecoderMp3 && dec.rate() == c.rate && dec.channels() == c.channels);
            CHECK(dec.length_frames48() == floor_frames48(c.src_frames, c.rate));
            CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
            std::vector<int16_t> ref;
            CHECK(static_cast<int64_t>(decode_all(dec, dec.length_frames48(), &ref)) == dec.length_frames48());
            CHECK(ref.size() == static_cast<size_t>(dec.length_frames48()) * 2);
            CHECK(rms(ref) > 100.0);
            // Both channels carry real audio (stereo) and the trimmed first/last regions are not silence.
            CHECK(channels_non_silent(ref, 0, static_cast<size_t>(dec.length_frames48())));
            if (c.channels == 2) {
                size_t diff = 0;
                for (size_t i = 0; i + 1 < ref.size(); i += 2) diff += std::abs(ref[i] - ref[i + 1]) > 4 ? 1 : 0;
                CHECK(diff > 100);
            }
            auto region_rms = [&](int64_t a, int64_t b) {
                double s = 0.0; size_t n = 0;
                for (int64_t i = a; i < b && i < static_cast<int64_t>(ref.size() / 2); ++i) {
                    s += static_cast<double>(ref[static_cast<size_t>(i) * 2]) * ref[static_cast<size_t>(i) * 2];
                    s += static_cast<double>(ref[static_cast<size_t>(i) * 2 + 1]) * ref[static_cast<size_t>(i) * 2 + 1];
                    n += 2;
                }
                return n ? std::sqrt(s / n) : 0.0;
            };
            CHECK(region_rms(0, 64) > 20.0);
            CHECK(region_rms(dec.length_frames48() - 256, dec.length_frames48()) > 20.0);
            // Seek windows after the source-aligned anchor match the sequential decode (hour-long ML only? no).
            const int64_t positions[] = {0, 123, dec.length_frames48() / 2 + 7, dec.length_frames48() - 480};
            for (int64_t pos : positions) {
                if (pos < 0 || pos >= dec.length_frames48()) continue;
                CHECK(dec.seek(pos) == LocalStatus::Ok);
                const size_t n = static_cast<size_t>(std::min<int64_t>(480, dec.length_frames48() - pos));
                std::vector<int16_t> got(n * 2, 0);
                size_t produced = 0;
                CHECK(dec.read(got.data(), n, &produced) == LocalStatus::Ok && produced == n);
                const WindowSnr snr = aligned_window_snr(got, 0, ref, static_cast<size_t>(pos), n);
                if (!snr_at_least_60db(snr)) {
                    std::printf("  mp3 seek SNR pos=%lld sig_rms=%.6f err_rms=%.6f\n", (long long)pos,
                                snr.signal_rms, snr.error_rms);
                }
                CHECK(snr.signal_rms > 20.0);  // explicit non-silence check for the compared window
                CHECK(snr_at_least_60db(snr));
            }
            xc_media_probe pb{};
            CHECK(probe_path(path, static_cast<int64_t>(bytes.size()), &pb) == kProbeOk);
            CHECK(pb.kind == kDecoderMp3 && pb.rate == c.rate && pb.channels == c.channels &&
                  pb.frames48 == dec.length_frames48());

            // Miscounted Xing frames: G skips the metadata frame, owns the delay/padding trim in the source
            // domain, and must produce the same presentation PCM and length as the reliable path.
            Bytes bad = bytes;
            size_t f0 = 0;
            if (bad.size() >= 10 && bad[0] == 'I' && bad[1] == 'D' && bad[2] == '3') {
                const size_t sz = (static_cast<size_t>(bad[6]) << 21) | (static_cast<size_t>(bad[7]) << 14) |
                                  (static_cast<size_t>(bad[8]) << 7) | bad[9];
                f0 = 10 + sz + ((bad[5] & 0x10) ? 10 : 0);
            }
            CHECK(f0 + 4 < bad.size());
            const uint8_t b1 = bad[f0 + 1], b2 = bad[f0 + 2], b3 = bad[f0 + 3];
            const int mode = (b3 >> 6) & 3;
            const int side = ((b1 >> 3) & 3) == 3 ? (mode == 3 ? 17 : 32) : (mode == 3 ? 9 : 17);
            const int prot = b1 & 1;
            const size_t tag_off = f0 + 4 + (prot ? 0 : 2) + side;
            CHECK(tag_off + 12 < bad.size());
            const bool is_xing = std::memcmp(bad.data() + tag_off, "Xing", 4) == 0 ||
                                 std::memcmp(bad.data() + tag_off, "Info", 4) == 0;
            CHECK(is_xing);
            const uint32_t flags = (static_cast<uint32_t>(bad[tag_off + 4]) << 24) |
                                   (static_cast<uint32_t>(bad[tag_off + 5]) << 16) |
                                   (static_cast<uint32_t>(bad[tag_off + 6]) << 8) | bad[tag_off + 7];
            CHECK((flags & 1) != 0);
            uint32_t count = (static_cast<uint32_t>(bad[tag_off + 8]) << 24) |
                             (static_cast<uint32_t>(bad[tag_off + 9]) << 16) |
                             (static_cast<uint32_t>(bad[tag_off + 10]) << 8) | bad[tag_off + 11];
            count += 5;
            bad[tag_off + 8] = static_cast<uint8_t>((count >> 24) & 0xFF);
            bad[tag_off + 9] = static_cast<uint8_t>((count >> 16) & 0xFF);
            bad[tag_off + 10] = static_cast<uint8_t>((count >> 8) & 0xFF);
            bad[tag_off + 11] = static_cast<uint8_t>(count & 0xFF);
            const std::wstring badp = tmp.file(L"miscounted.mp3");
            CHECK(write_bytes(badp, bad));
            LocalReader br;
            CHECK(br.open_private(badp.c_str(), static_cast<int64_t>(bad.size())) == LocalStatus::Ok);
            LocalDecoder bdec;
            CHECK(bdec.open(br, kDecoderMp3) == LocalStatus::Ok);
            CHECK(bdec.length_frames48() == dec.length_frames48());
            CHECK(local_validate_decoder(bdec) == LocalStatus::Ok);
            std::vector<int16_t> bref;
            CHECK(static_cast<int64_t>(decode_all(bdec, bdec.length_frames48(), &bref)) == bdec.length_frames48());
            CHECK(bref.size() == ref.size());
            const WindowSnr bsnr =
                aligned_window_snr(bref, 0, ref, 0, static_cast<size_t>(dec.length_frames48()));
            if (!snr_at_least_60db(bsnr)) {
                std::printf("  mp3 miscounted xing SNR sig_rms=%.6f err_rms=%.6f\n", bsnr.signal_rms,
                            bsnr.error_rms);
            }
            CHECK(bsnr.signal_rms > 20.0);
            CHECK(snr_at_least_60db(bsnr));
        }
    }
    // Incomplete nonzero LAME extension (36 bytes required by dr_mp3): rejected by G instead of leaving the
    // metadata frame in the audio stream while G delegates trim.
    {
        Mp3Fixture m = build_mp3(1, 48000, 48000, false, false, true, 1105, 200, 0);
        CHECK(m.xing && m.xing_reliable);
        // 48 kHz mono 56 kbps => 168-byte frame; LAME extension starts at 4+17+120=141, leaving 27 bytes.
        Bytes b;
        const size_t orig_frame = 144 * 128000 / 48000;
        CHECK(m.bytes.size() > orig_frame);
        b.insert(b.end(), m.bytes.begin(), m.bytes.begin() + 168);
        b[2] = static_cast<uint8_t>((b[2] & 0x0F) | (4 << 4));  // bitrate index 4 = 56 kbps
        b.insert(b.end(), m.bytes.begin() + static_cast<std::ptrdiff_t>(orig_frame), m.bytes.end());
        const std::wstring p = tmp.file(L"short_lame.mp3");
        CHECK(write_bytes(p, b));
        LocalReader r;
        CHECK(r.open_private(p.c_str(), static_cast<int64_t>(b.size())) == LocalStatus::Ok);
        LocalDecoder d;
        CHECK(d.open(r, kDecoderMp3) == LocalStatus::Invalid);
    }
    // G9 exact-fit Xing frame (MPEG-2 mono 24 kHz 8 kbps padded = 25 bytes: header + side info + Xing flags
    // and frame count with zero bytes remaining) must be rejected: dr_mp3 requires one extension byte before
    // skipping the metadata frame, so accepting it would keep an extra leading frame and truncate the tail.
    {
        Mp3Mpeg2Fixture exact = build_mp3_mpeg2_mono_xing(24000, 1, 3, 3);
        CHECK(exact.frame_bytes == 25 && !exact.bytes.empty());
        const std::wstring p = tmp.file(L"xing_exact_fit.mp3");
        CHECK(write_bytes(p, exact.bytes));
        LocalReader r;
        CHECK(r.open_private(p.c_str(), static_cast<int64_t>(exact.bytes.size())) == LocalStatus::Ok);
        LocalDecoder d;
        CHECK(d.open(r, kDecoderMp3) == LocalStatus::Invalid);
        xc_media_probe pb{};
        CHECK(probe_path(p, static_cast<int64_t>(exact.bytes.size()), &pb) == kProbeInvalid);
    }
    // G9 zero-extension boundary fixture: MPEG-2 mono 22.05 kHz 8 kbps = 26 bytes leaves exactly one
    // extension byte (zero) after the Xing count; dr_mp3 skips the metadata frame and applies no trim, so G
    // accepts it consistently and decodes the verified audio frame count (explicit silence check).
    {
        Mp3Mpeg2Fixture zeroext = build_mp3_mpeg2_mono_xing(22050, 0, 3, 3);
        CHECK(zeroext.frame_bytes == 26 && !zeroext.bytes.empty());
        const std::wstring p = tmp.file(L"xing_zero_ext.mp3");
        CHECK(write_bytes(p, zeroext.bytes));
        LocalReader r;
        CHECK(r.open_private(p.c_str(), static_cast<int64_t>(zeroext.bytes.size())) == LocalStatus::Ok);
        LocalDecoder d;
        CHECK(d.open(r, kDecoderMp3) == LocalStatus::Ok);
        CHECK(d.kind() == kDecoderMp3 && d.rate() == 22050 && d.channels() == 1);
        CHECK(d.length_frames48() == zeroext.frames48);
        CHECK(local_validate_decoder(d) == LocalStatus::Ok);
        std::vector<int16_t> decoded;
        CHECK(static_cast<int64_t>(decode_all(d, zeroext.frames48, &decoded)) == zeroext.frames48);
        CHECK(pcm_is_silent(decoded, 0, static_cast<size_t>(zeroext.frames48)));
    }

    // ---- MP3: VBR + ID3v2, no Xing (verified frame-count length) ----
    {
        Mp3Fixture m = build_mp3(1, 44100, 44100 * 4 + 317, true, true, false, 0, 0, 0);
        CHECK(m.bytes.size() > 1000);
        const std::wstring path = tmp.file(L"vbr_id3.mp3");
        CHECK(write_bytes(path, m.bytes));
        LocalReader reader;
        CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(m.bytes.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(reader, kDecoderMp3) == LocalStatus::Ok);
        CHECK(dec.kind() == kDecoderMp3 && dec.rate() == 44100 && dec.channels() == 1);
        CHECK(dec.length_frames48() == m.frames48);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        std::vector<int16_t> decoded;
        CHECK(static_cast<int64_t>(decode_all(dec, m.frames48, &decoded)) == m.frames48);
        // Synthetic zero-filled MPEG frames are expected exact silence (explicit check, not an audio claim).
        CHECK(pcm_is_silent(decoded, 0, static_cast<size_t>(m.frames48)));
        CHECK(dec.seek(m.frames48 / 2 + 5) == LocalStatus::Ok);
        int16_t block[960 * 2];
        size_t produced = 0;
        CHECK(dec.read(block, 960, &produced) == LocalStatus::Ok && produced == 960);
        CHECK(dec.seek(0) == LocalStatus::Ok);
        produced = 0;
        CHECK(dec.read(block, 960, &produced) == LocalStatus::Ok && produced == 960);
        xc_media_probe probe{};
        CHECK(probe_path(path, static_cast<int64_t>(m.bytes.size()), &probe) == kProbeOk);
        CHECK(probe.kind == kDecoderMp3 && probe.rate == 44100 && probe.channels == 1 && probe.frames48 == m.frames48);
    }
    // MP3: Xing/LAME reliable header: encoder delay/padding honored exactly once by dr_mp3.
    {
        Mp3Fixture m = build_mp3(2, 48000, 48000 * 2, false, false, true, 1105, 200, 0);
        CHECK(m.xing && m.xing_reliable);
        const std::wstring path = tmp.file(L"xing_lame.mp3");
        CHECK(write_bytes(path, m.bytes));
        LocalReader reader;
        CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(m.bytes.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(reader, kDecoderMp3) == LocalStatus::Ok);
        CHECK(dec.length_frames48() == m.frames48);
        CHECK(m.frames48 == m.audio_frames * 1152 - 1105 - 200);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        std::vector<int16_t> decoded;
        CHECK(static_cast<int64_t>(decode_all(dec, m.frames48, &decoded)) == m.frames48);
        CHECK(pcm_is_silent(decoded, 0, static_cast<size_t>(m.frames48)));
        CHECK(dec.seek(m.frames48 - 400) == LocalStatus::Ok);
        size_t produced = 0;
        int16_t block[960 * 2];
        CHECK(dec.read(block, 960, &produced) == LocalStatus::Ok && produced == 400);
        produced = 5;
        CHECK(dec.read(block, 64, &produced) == LocalStatus::Eof && produced == 0);
    }
    // MP3 44.1 kHz mono reliable Xing/LAME: trim honored once and converted length matches the verified count.
    {
        Mp3Fixture m = build_mp3(1, 44100, 44100 * 2, false, true, true, 1105, 200, 0);
        CHECK(m.xing && m.xing_reliable);
        const std::wstring path = tmp.file(L"xing44.mp3");
        CHECK(write_bytes(path, m.bytes));
        LocalReader reader;
        CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(m.bytes.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(reader, kDecoderMp3) == LocalStatus::Ok);
        CHECK(dec.length_frames48() == m.frames48);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        std::vector<int16_t> decoded;
        CHECK(static_cast<int64_t>(decode_all(dec, m.frames48, &decoded)) == m.frames48);
        CHECK(pcm_is_silent(decoded, 0, static_cast<size_t>(m.frames48)));
        CHECK(dec.seek(m.frames48 / 2 + 3) == LocalStatus::Ok);
        size_t produced = 0;
        int16_t blockbuf[960 * 2];
        CHECK(dec.read(blockbuf, 960, &produced) == LocalStatus::Ok && produced == 960);
    }
    // MP3 bounded ID3v2.4 with a valid mirrored footer (3DI + version/flags/size) skipped exactly; malformed
    // zero footers, v2.3 footer flags and mismatched footer fields are rejected (G10).
    {
        Mp3Fixture m = build_mp3(1, 48000, 48000, true, false, false, 0, 0, 0);
        Bytes b = m.bytes;
        b[3] = 4;      // ID3v2.4
        b[5] = 0x10;   // footer present
        Bytes footer = {'3', 'D', 'I', b[3], b[4], b[5], b[6], b[7], b[8], b[9]};
        b.insert(b.begin() + 10 + 64, footer.begin(), footer.end());
        const std::wstring path = tmp.file(L"id3footer.mp3");
        CHECK(write_bytes(path, b));
        LocalReader reader;
        CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(b.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(reader, kDecoderMp3) == LocalStatus::Ok);
        CHECK(dec.length_frames48() == m.frames48);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        auto expect_bad = [&](const Bytes& bad, const wchar_t* name) {
            const std::wstring p = tmp.file(name);
            CHECK(write_bytes(p, bad));
            LocalReader r;
            CHECK(r.open_private(p.c_str(), static_cast<int64_t>(bad.size())) == LocalStatus::Ok);
            LocalDecoder d;
            CHECK(d.open(r, kDecoderMp3) == LocalStatus::Invalid);
        };
        Bytes zero = m.bytes;
        zero[3] = 4;
        zero[5] = 0x10;
        zero.insert(zero.begin() + 10 + 64, 10, 0);
        expect_bad(zero, L"id3zero.mp3");
        Bytes v3 = m.bytes;
        v3[5] = 0x10;  // footer flag is undefined for ID3v2.3
        v3.insert(v3.begin() + 10 + 64, 10, 0);
        expect_bad(v3, L"id3v3footer.mp3");
        Bytes bad_id = b;
        bad_id[10 + 64] = 'X';
        expect_bad(bad_id, L"id3badid.mp3");
        Bytes bad_ver = b;
        bad_ver[10 + 64 + 3] = 3;
        expect_bad(bad_ver, L"id3badver.mp3");
        Bytes bad_size = b;
        bad_size[10 + 64 + 9] ^= 1;
        expect_bad(bad_size, L"id3badsize.mp3");
        Bytes bad_flags = b;
        bad_flags[10 + 64 + 5] = 0x00;
        expect_bad(bad_flags, L"id3badflags.mp3");
    }
    // MP3: unreliable Xing frame count -> sparse verified scan + self trim (one trim step, verified length).
    {
        Mp3Fixture m = build_mp3(1, 44100, 44100 * 2, false, true, true, 1105, 200, 7);
        CHECK(m.xing && !m.xing_reliable);
        const std::wstring path = tmp.file(L"xing_bad.mp3");
        CHECK(write_bytes(path, m.bytes));
        LocalReader reader;
        CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(m.bytes.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(reader, kDecoderMp3) == LocalStatus::Ok);
        CHECK(dec.length_frames48() == m.frames48);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        std::vector<int16_t> decoded;
        CHECK(static_cast<int64_t>(decode_all(dec, m.frames48, &decoded)) == m.frames48);
        CHECK(pcm_is_silent(decoded, 0, static_cast<size_t>(m.frames48)));
        CHECK(dec.seek(m.frames48 - 500) == LocalStatus::Ok);
        size_t produced = 0;
        int16_t block[960 * 2];
        CHECK(dec.read(block, 960, &produced) == LocalStatus::Ok && produced == 500);
    }
    // MP3 malformed: isolated sync, truncated frame, wrong kind.
    {
        Mp3Fixture m = build_mp3(1, 48000, 4800, false, false, false, 0, 0, 0);
        // Find first frame offset (no ID3 => 0); copy exactly one frame (576? 1152 spf, 128kbps 48k => 384 bytes).
        const int frame_bytes = 144 * 128000 / 48000;
        Bytes single(m.bytes.begin(), m.bytes.begin() + frame_bytes);
        const std::wstring p1 = tmp.file(L"single.mp3");
        CHECK(write_bytes(p1, single));
        LocalReader r1;
        CHECK(r1.open_private(p1.c_str(), static_cast<int64_t>(single.size())) == LocalStatus::Ok);
        LocalDecoder d1;
        CHECK(d1.open(r1, kDecoderMp3) == LocalStatus::Invalid);
        Bytes trunc = m.bytes;
        trunc.resize(trunc.size() - 10);  // truncated frame extent
        const std::wstring p2 = tmp.file(L"bad_tail.mp3");
        CHECK(write_bytes(p2, trunc));
        LocalReader r2;
        CHECK(r2.open_private(p2.c_str(), static_cast<int64_t>(trunc.size())) == LocalStatus::Ok);
        LocalDecoder d2;
        CHECK(d2.open(r2, kDecoderMp3) == LocalStatus::Invalid);
        // Wrong kind: ADTS bytes are never retried as MP3.
        Bytes adts = build_adts({testmedia::silent_lc_stereo_au(), testmedia::silent_lc_stereo_au()}, 48000, 2,
                                false);
        const std::wstring p3 = tmp.file(L"looks_adts.mp3");
        CHECK(write_bytes(p3, adts));
        LocalReader r3;
        CHECK(r3.open_private(p3.c_str(), static_cast<int64_t>(adts.size())) == LocalStatus::Ok);
        LocalDecoder d3;
        CHECK(d3.open(r3, kDecoderMp3) == LocalStatus::Invalid);
    }
    // File-level guards: wrong size, directory / non-regular paths rejected before decoding.
    {
        auto pcm = gen_pcm(1, 48000, 4800);
        Bytes wav = build_wav(pcm.data(), 1, 48000, 4800, 16, 1);
        const std::wstring path = tmp.file(L"size.wav");
        CHECK(write_bytes(path, wav));
        LocalReader r;
        CHECK(r.open_private(path.c_str(), static_cast<int64_t>(wav.size()) + 1) == LocalStatus::Invalid);
        LocalReader rd;
        CHECK(rd.open_private(tmp.path.c_str(), 100) == LocalStatus::Invalid);
        LocalReader rn;
        CHECK(rn.open_private((tmp.path + L"\\missing.wav").c_str(), 100) == LocalStatus::Io);
    }
#else
    report_skip_or_fail_suite("local WAV/FLAC/MP3 decoders (Windows only)");
#endif
}

// =====================================================================================================
static void test_local_adts_index() {
#if defined(_WIN32)
    using namespace xc;
    using namespace localmedia;
    using namespace localtest;
    CHECK(verify_required_capabilities("local ADTS index/MF gate"));
    TempDir tmp;
    CHECK(tmp.ok);
    if (!tmp.ok) return;

    const std::vector<uint8_t> au_mono = testmedia::silent_lc_mono_au();
    const std::vector<uint8_t> au_stereo = testmedia::silent_lc_stereo_au();
    std::vector<std::vector<uint8_t>> aus(40, au_stereo);
    const int rate = 44100;
    const int channels = 2;
    const int64_t expect_frames48 = floor_frames48(40 * 1024, rate);

    // ---- Pure index: no CRC and CRC headers ----
    for (int crc = 0; crc < 2; ++crc) {
        Bytes bytes = build_adts(aus, rate, channels, crc != 0);
        const std::wstring path = tmp.file(crc ? L"crc.aac" : L"nocrc.aac");
        CHECK(write_bytes(path, bytes));
        LocalReader r;
        CHECK(r.open_private(path.c_str(), static_cast<int64_t>(bytes.size())) == LocalStatus::Ok);
        std::shared_ptr<AdtsIndex> idx;
        CHECK(adts_parse_reader(r, &idx) == LocalStatus::Ok);
        if (idx) {
            CHECK(idx->frame_count == 40);
            CHECK(idx->sample_rate == rate && idx->channels == channels);
            CHECK(idx->sample_rate_index == 4);
            CHECK(idx->asc_len == 2);
            const std::vector<uint8_t> asc = testmedia::lc_asc(rate, channels);
            CHECK(asc.size() == 2 && idx->asc[0] == asc[0] && idx->asc[1] == asc[1]);
            CHECK(idx->source_frames == 40 * 1024);
            CHECK(idx->frames48 == expect_frames48);
            const int hdr = crc ? 9 : 7;
            CHECK(idx->frames[0].header_size == hdr);
            CHECK(idx->frames[0].payload_offset == static_cast<uint32_t>(hdr));
            CHECK(idx->frames[0].payload_size == au_stereo.size());
            CHECK(idx->frames[1].payload_offset == static_cast<uint32_t>(hdr + au_stereo.size() + hdr));
        }
        // Full positive decode/probe path with real MF LC (or explicit runtime-missing branch).
        xc_media_probe probe{};
        const int pr = probe_path(path, static_cast<int64_t>(bytes.size()), &probe);
        const bool lc = (xc_decoder_mask() & static_cast<uint32_t>(kDecoderAdtsLc)) != 0;
        if (lc) {
            CHECK(pr == kProbeOk);
            CHECK(probe.kind == kDecoderAdtsLc && probe.rate == rate && probe.channels == channels &&
                  probe.frames48 == expect_frames48);
            MtaThreadScope scope;
            CHECK(scope.ok());
            LocalDecoder dec;
            {
                CHECK(dec.open(r, kDecoderAdtsLc) == LocalStatus::Ok);
                CHECK(dec.kind() == kDecoderAdtsLc && dec.length_frames48() == expect_frames48);
                CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
                std::vector<int16_t> decoded;
                CHECK(static_cast<int64_t>(decode_all(dec, expect_frames48, &decoded)) == expect_frames48);
                int nonzero = 0;
                for (int16_t v : decoded) nonzero += v != 0 ? 1 : 0;
                CHECK(nonzero == 0);  // silent LC access units
                // Non-grid seek + backward seek + exact end partial block.
                const int64_t pos = expect_frames48 / 3 + 17;
                CHECK(dec.seek(pos) == LocalStatus::Ok);
                int16_t buf[960 * 2];
                size_t produced = 0;
                CHECK(dec.read(buf, 960, &produced) == LocalStatus::Ok && produced == 960);
                CHECK(dec.seek(0) == LocalStatus::Ok);
                produced = 0;
                CHECK(dec.read(buf, 960, &produced) == LocalStatus::Ok && produced == 960);
                const int64_t tail = expect_frames48 - 500;
                CHECK(dec.seek(tail) == LocalStatus::Ok);
                produced = 0;
                CHECK(dec.read(buf, 960, &produced) == LocalStatus::Ok && produced == 500);
                produced = 7;
                CHECK(dec.read(buf, 16, &produced) == LocalStatus::Eof && produced == 0);
            }
        } else {
            CHECK(pr == kProbeRuntimeMissing);
            MtaThreadScope scope;
            LocalDecoder dec;
            CHECK(dec.open(r, kDecoderAdtsLc) == LocalStatus::Ok);
            CHECK(local_validate_decoder(dec) == LocalStatus::Runtime);
        }
    }

    // ---- G16: MPEG-2 ID=1 headers, arbitrary CRC bytes ignored, midstream ID change rejected ----
    {
        Bytes id1 = build_adts(aus, rate, channels, false, 1, 0, -1, -1, 1);
        const std::wstring p1 = tmp.file(L"id1.aac");
        CHECK(write_bytes(p1, id1));
        LocalReader r1;
        CHECK(r1.open_private(p1.c_str(), static_cast<int64_t>(id1.size())) == LocalStatus::Ok);
        std::shared_ptr<AdtsIndex> idx;
        CHECK(adts_parse_reader(r1, &idx) == LocalStatus::Ok);
        if (idx) {
            CHECK(idx->frame_count == 40 && idx->sample_rate == rate && idx->channels == channels);
            CHECK(idx->frames[0].header_size == 7 && idx->frames[0].payload_size == au_stereo.size());
        }
        const bool lc = (xc_decoder_mask() & static_cast<uint32_t>(kDecoderAdtsLc)) != 0;
        xc_media_probe pb{};
        CHECK(probe_path(p1, static_cast<int64_t>(id1.size()), &pb) == (lc ? kProbeOk : kProbeRuntimeMissing));
        if (lc) {
            CHECK(pb.kind == kDecoderAdtsLc && pb.rate == rate && pb.channels == channels &&
                  pb.frames48 == expect_frames48);
        }
        // CRC presence only changes header size/payload offset. The two CRC bytes are not validated: mutating
        // them changes nothing about the extracted raw AUs or the probe/decode outcome.
        Bytes crc = build_adts(aus, rate, channels, true);
        const int hdr = 9;
        const size_t stride = static_cast<size_t>(hdr + au_stereo.size());
        crc[7] ^= 0x5A;
        crc[8] ^= 0xA5;
        crc[stride + 7] ^= 0xFF;
        crc[stride + 8] ^= 0x00;
        const std::wstring p2 = tmp.file(L"crcbytes.aac");
        CHECK(write_bytes(p2, crc));
        LocalReader r2;
        CHECK(r2.open_private(p2.c_str(), static_cast<int64_t>(crc.size())) == LocalStatus::Ok);
        std::shared_ptr<AdtsIndex> idx2;
        CHECK(adts_parse_reader(r2, &idx2) == LocalStatus::Ok);
        if (idx2) {
            CHECK(idx2->frame_count == 40 && idx2->frames[0].header_size == 9);
            CHECK(idx2->frames[0].payload_offset == 9);
            CHECK(idx2->frames[0].payload_size == au_stereo.size());
            CHECK(idx2->frames[1].payload_offset == 9 + au_stereo.size() + 9);
        }
        xc_media_probe pb2{};
        CHECK(probe_path(p2, static_cast<int64_t>(crc.size()), &pb2) == (lc ? kProbeOk : kProbeRuntimeMissing));
    }

    // ---- Malformed / unsupported ADTS ----
    {
        Bytes base = build_adts(aus, rate, channels, false);
        const std::wstring path = tmp.file(L"bad.aac");
        auto expect_invalid = [&](const Bytes& b) {
            CHECK(write_bytes(path, b));
            LocalReader r;
            CHECK(r.open_private(path.c_str(), static_cast<int64_t>(b.size())) == LocalStatus::Ok);
            std::shared_ptr<AdtsIndex> idx;
            CHECK(adts_parse_reader(r, &idx) == LocalStatus::Invalid);
            xc_media_probe pb{};
            CHECK(probe_path(path, static_cast<int64_t>(b.size()), &pb) == kProbeInvalid);
        };
        auto expect_unsupported = [&](const Bytes& b) {
            CHECK(write_bytes(path, b));
            LocalReader r;
            CHECK(r.open_private(path.c_str(), static_cast<int64_t>(b.size())) == LocalStatus::Ok);
            std::shared_ptr<AdtsIndex> idx;
            CHECK(adts_parse_reader(r, &idx) == LocalStatus::Unsupported);
            xc_media_probe pb{};
            CHECK(probe_path(path, static_cast<int64_t>(b.size()), &pb) == kProbeUnsupported);
        };
        Bytes trunc = base;
        trunc.pop_back();
        expect_invalid(trunc);
        // Changing the MPEG ID (ID=0 -> ID=1) midstream.
        {
            Bytes b = base;
            const size_t second = 7 + au_stereo.size();
            b[second + 1] ^= 0x08;
            expect_invalid(b);
        }
        // Changing sample-frequency index inside the extent.
        {
            Bytes b = base;
            const size_t second = 7 + au_stereo.size();
            b[second + 2] = static_cast<uint8_t>((b[second + 2] & 0xC3) | (3 << 2));  // 48 kHz
            expect_invalid(b);
        }
        // Changing channel configuration inside the extent.
        {
            Bytes b = base;
            const size_t second = 7 + au_stereo.size();
            b[second + 2] = static_cast<uint8_t>(b[second + 2] & ~1u);  // ch high bit 0
            b[second + 3] = static_cast<uint8_t>((b[second + 3] & 0x3F) | (1u << 6));
            expect_invalid(b);
        }
        // Profile Main (0) vs LC (1).
        expect_unsupported(build_adts(aus, rate, channels, false, 0));
        // Non-zero raw data blocks.
        expect_unsupported(build_adts(aus, rate, channels, false, 1, 1));
        // ADIF / LOAS are unsupported containers, never ADTS.
        {
            Bytes adif(64, 0);
            std::memcpy(adif.data(), "ADIF", 4);
            expect_unsupported(adif);
            Bytes loas(64, 0);
            loas[0] = 0x56;
            loas[1] = 0xE0;
            expect_unsupported(loas);
            // 96 kHz ADTS is valid but outside the MF LC 8..48 kHz range.
            expect_unsupported(build_adts(aus, 48000, channels, false, 1, 0, 0, 2));
            // 3-channel config (channel_configuration=3) unsupported.
            expect_unsupported(build_adts(aus, 48000, channels, false, 1, 0, -1, 3));
        }
        // Wrong expected kind on an ADTS file is rejected, not retried as WAV.
        {
            CHECK(write_bytes(path, base));
            LocalReader r;
            CHECK(r.open_private(path.c_str(), static_cast<int64_t>(base.size())) == LocalStatus::Ok);
            LocalDecoder d;
            CHECK(d.open(r, kDecoderWav) == LocalStatus::Invalid);
        }
    }

    // ---- Positive non-silent decode from the Windows AAC encoder fixture when available ----
    if ((xc_decoder_mask() & static_cast<uint32_t>(kDecoderAdtsLc)) != 0) {
        testmedia::AacFixture f;
        if (testmedia::try_encoded_fixture(44100, 2, &f) && !f.aus.empty()) {
            Bytes bytes = build_adts(f.aus, f.rate, f.channels, false);
            const std::wstring path = tmp.file(L"tone.aac");
            CHECK(write_bytes(path, bytes));
            const int64_t expect = floor_frames48(static_cast<int64_t>(f.aus.size()) * 1024, f.rate);
            LocalReader r;
            CHECK(r.open_private(path.c_str(), static_cast<int64_t>(bytes.size())) == LocalStatus::Ok);
            {
                MtaThreadScope scope;
                CHECK(scope.ok());
                LocalDecoder dec;
                {
                    CHECK(dec.open(r, kDecoderAdtsLc) == LocalStatus::Ok);
                    CHECK(dec.length_frames48() == expect);
                    CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
                    std::vector<int16_t> decoded;
                    CHECK(static_cast<int64_t>(decode_all(dec, expect, &decoded)) == expect);
                    CHECK(rms(decoded) > 5.0);
                    const int64_t spos = expect / 2 + 9;
                    CHECK(dec.seek(spos) == LocalStatus::Ok);
                    int16_t buf[960 * 2];
                    size_t produced = 0;
                    CHECK(dec.read(buf, 960, &produced) == LocalStatus::Ok && produced == 960);
                    std::vector<int16_t> got(buf, buf + 960 * 2);
                    const WindowSnr snr = aligned_window_snr(got, 0, decoded, static_cast<size_t>(spos), 960);
                    if (!snr_at_least_60db(snr)) {
                        std::printf("  adts seek SNR sig_rms=%.6f err_rms=%.6f\n", snr.signal_rms, snr.error_rms);
                    }
                    CHECK(snr.signal_rms > 20.0);
                    CHECK(snr_at_least_60db(snr));
                }
            }
            xc_media_probe pb{};
            CHECK(probe_path(path, static_cast<int64_t>(bytes.size()), &pb) == kProbeOk);
            CHECK(pb.kind == kDecoderAdtsLc && pb.frames48 == expect);

            // Track-level ADTS rendering: preparation worker validates/indexes, decoder_main-style external
            // DecoderContext drive the stripped raw AUs through the shared MF path and fill PcmStore.
            {
                const std::wstring tpath = tmp.file(L"track.aac");
                CHECK(write_bytes(tpath, bytes));
                auto sh = std::make_shared<Shared>();
                auto tr = std::make_shared<Track>(77, sh, tpath, static_cast<int64_t>(bytes.size()), kDecoderAdtsLc);
                xc_track_info ti{};
                for (int i = 0; i < 15000; ++i) {
                    tr->info(&ti);
                    if (ti.header_ready || ti.error != 0) break;
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(ti.header_ready == 1 && ti.error == 0);
                CHECK(ti.duration_samples == expect);
                CHECK(ti.channels == 2 && ti.sample_rate == 48000);
                {
                    MtaThreadScope scope;
                    CHECK(scope.ok());
                    DecoderContext ctx;
                    for (int i = 0; i < 2000; ++i) {
                        if (!tr->decode_some(0, expect, 50, &ctx)) break;
                    }
                }
                tr->info(&ti);
                CHECK(ti.error == 0);
                CHECK(tr->orig.first_missing(0, expect) == expect);
                int16_t pcm[960 * 2] = {};
                CHECK(tr->orig_read(0, pcm, 960) == 960);
                int nonzero = 0;
                for (int i = 0; i < 960 * 2; ++i) nonzero += pcm[i] != 0 ? 1 : 0;
                CHECK(nonzero > 20);
                int64_t nf_from = -1, nf_to = -1;
                CHECK(!tr->next_fetch(65536, &nf_from, &nf_to));
            }
        } else if (full_rig_required()) {
            std::printf("FAIL full-rig ADTS positive fixture unavailable\n");
            CHECK(false);
        } else {
            std::printf("SKIP encoded ADTS positive fixture unavailable\n");
        }
    } else if (full_rig_required()) {
        std::printf("FAIL full-rig ADTS-LC bit unavailable\n");
        CHECK(false);
    }

    // ---- G7: rendering ADTS never creates a private MF context; missing decoder-thread context is a late
    // typed XC_ERR_STATE failure; context instance changes invalidate cached decoder state; held tracks own
    // no COM/MF state past engine destruction and remain safe when reattached ----
    if ((xc_decoder_mask() & static_cast<uint32_t>(kDecoderAdtsLc)) != 0) {
        local_test::reset_stats();
        Bytes bytes = build_adts(aus, rate, channels, false);
        const std::wstring path = tmp.file(L"g7.aac");
        CHECK(write_bytes(path, bytes));
        // (a) Scoped ADTS decoder with external context binding: pointer/instance changes report changed.
        {
            LocalReader r;
            CHECK(r.open_private(path.c_str(), static_cast<int64_t>(bytes.size())) == LocalStatus::Ok);
            std::shared_ptr<AdtsIndex> idx;
            CHECK(adts_parse_reader(r, &idx) == LocalStatus::Ok);
            MtaThreadScope scope;
            CHECK(scope.ok());
            DecoderContext c1, c2;
            LocalDecoder dec;
            CHECK(dec.open_adts_with_index(r, idx, true) == LocalStatus::Ok);
            CHECK(dec.bind_external_aac_context(&c1));
            CHECK(!dec.bind_external_aac_context(&c1));
            CHECK(dec.seek(0) == LocalStatus::Ok);
            int16_t buf[240 * 2];
            size_t produced = 0;
            CHECK(dec.read(buf, 240, &produced) == LocalStatus::Ok && produced == 240);
            CHECK(dec.bind_external_aac_context(&c2));  // distinct instance id invalidates pending state
            CHECK(!dec.bind_external_aac_context(&c2));
            CHECK(dec.seek(0) == LocalStatus::Ok);
            produced = 0;
            CHECK(dec.read(buf, 240, &produced) == LocalStatus::Ok && produced == 240);
            // external-only decoder rejects a null context instead of creating a private one.
            CHECK(dec.bind_external_aac_context(nullptr));
            produced = 5;
            CHECK(dec.read(buf, 16, &produced) != LocalStatus::Ok && produced == 0);
        }
        CHECK(aac_test_lease_count() == 0 && aac_test_active_transforms() == 0 &&
              aac_test_active_samples() == 0 && aac_test_active_buffers() == 0);
        // (b) Track rendering: null context fails terminally with XC_ERR_STATE and no lease leak.
        std::shared_ptr<Track> held_track;
        {
            auto sh = std::make_shared<Shared>();
            auto tr = std::make_shared<Track>(81, sh, path, static_cast<int64_t>(bytes.size()), kDecoderAdtsLc);
            xc_track_info ti{};
            for (int i = 0; i < 15000; ++i) {
                tr->info(&ti);
                if (ti.header_ready || ti.error != 0) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ti.header_ready == 1 && ti.error == 0);
            CHECK(!tr->decode_some(0, static_cast<int64_t>(aus.size()) * 1024, 25, nullptr));
            tr->info(&ti);
            CHECK(ti.error == XC_ERR_STATE);
            CHECK(aac_test_lease_count() == 0 && aac_test_active_transforms() == 0);
        }
        // (c) Replacement of the per-track context after partial decode resumes correctly.
        {
            auto sh = std::make_shared<Shared>();
            auto tr = std::make_shared<Track>(82, sh, path, static_cast<int64_t>(bytes.size()), kDecoderAdtsLc);
            xc_track_info ti{};
            for (int i = 0; i < 15000; ++i) {
                tr->info(&ti);
                if (ti.header_ready || ti.error != 0) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ti.header_ready == 1 && ti.error == 0);
            MtaThreadScope scope;
            CHECK(scope.ok());
            DecoderContext c1, c2;
            {
                // G16: the first decode pass may exhaust its wall budget configuring Media Foundation and
                // return success without PCM. Wait for actual PCM coverage across bounded passes.
                bool saw_pcm = false;
                for (int i = 0; i < 500 && tr->orig.first_missing(0, 9600) < 9600; ++i) {
                    const bool did = tr->decode_some(0, 9600, 1, &c1);
                    if (tr->orig.first_missing(0, 9600) > 0) saw_pcm = true;
                    if (!did && tr->orig.first_missing(0, 9600) < 9600) {
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                }
                CHECK(saw_pcm);
                CHECK(tr->orig.first_missing(0, 9600) == 9600);
            }
            const int64_t expect_end = static_cast<int64_t>(aus.size()) * 1024 * 48000 / rate;
            for (int i = 0; i < 2000; ++i) {
                if (!tr->decode_some(0, expect_end, 25, &c2)) break;
            }
            tr->info(&ti);
            CHECK(ti.error == 0);
            CHECK(tr->orig.first_missing(0, expect_end) == expect_end);
        }
        CHECK(aac_test_lease_count() == 0 && aac_test_active_transforms() == 0 &&
              aac_test_active_samples() == 0 && aac_test_active_buffers() == 0);
        // (d) Failed decoder-thread MTA after successful preparation, then retire/reattach a held track.
        {
            auto e = std::make_unique<Engine>(48000, 0);
            held_track = std::make_shared<Track>(e->next_track_id(), e->shared(), path,
                                                 static_cast<int64_t>(bytes.size()), kDecoderAdtsLc);
            xc_track_info ti{};
            for (int i = 0; i < 15000; ++i) {
                held_track->info(&ti);
                if (ti.header_ready || ti.error != 0) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ti.header_ready == 1 && ti.error == 0);
            e->test_set_worker_mta_failed(true);
            e->set_track(held_track, 0);
            bool failed = false;
            for (int i = 0; i < 2000; ++i) {
                if (held_track->has_error()) { failed = true; break; }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(failed);
            held_track->info(&ti);
            CHECK(ti.error == XC_ERR_STATE);
            CHECK(aac_test_lease_count() == 0 && aac_test_active_transforms() == 0);
            // Retire and reattach the held track: still a late typed error, never a private context. Pause the
            // decoder worker at the worker gate, apply the reattach, then release and wait for a completed
            // worker pass (actual boundary acknowledgement instead of a fixed sleep).
            e->test_worker_gate_arm(true);
            CHECK(e->test_wait_worker_gate_entered(3000));
            e->set_track(nullptr, 0);
            e->set_track(held_track, 0);
            const uint64_t passes_before = e->test_decoder_passes();
            e->test_worker_gate_arm(false);
            e->test_worker_gate_release();
            CHECK(e->test_wait_decoder_passes(passes_before + 1, 3000));
            held_track->info(&ti);
            CHECK(ti.error == XC_ERR_STATE);
            CHECK(aac_test_lease_count() == 0 && aac_test_active_transforms() == 0);
            // Another local decoder track remains playable on the same worker (only AAC is unavailable).
            auto pcm = gen_pcm(1, 48000, 9600);
            Bytes wav = build_wav(pcm.data(), 1, 48000, 9600, 16, 1);
            const std::wstring wpath = tmp.file(L"g7.wav");
            CHECK(write_bytes(wpath, wav));
            auto wavt = std::make_shared<Track>(e->next_track_id(), e->shared(), wpath,
                                                static_cast<int64_t>(wav.size()), kDecoderWav);
            for (int i = 0; i < 15000; ++i) {
                wavt->info(&ti);
                if (ti.header_ready || ti.error != 0) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ti.header_ready == 1 && ti.error == 0);
            e->set_track(wavt, 0);
            bool wav_ok = false;
            for (int i = 0; i < 3000; ++i) {
                if (wavt->orig.first_missing(0, 9600) == 9600) { wav_ok = true; break; }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(wav_ok);
            e->stop();
        }
        // (e) Healthy ADTS lifecycle: decode through decoder_main, retire and acknowledge context destruction,
        // then reattach and require uncached decoding through a freshly created DecoderContext.
        {
            auto e = std::make_unique<Engine>(48000, 0);
            auto healthy = std::make_shared<Track>(e->next_track_id(), e->shared(), path,
                                                   static_cast<int64_t>(bytes.size()), kDecoderAdtsLc);
            xc_track_info ti{};
            for (int i = 0; i < 15000; ++i) {
                healthy->info(&ti);
                if (ti.header_ready || ti.error != 0) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ti.header_ready == 1 && ti.error == 0);
            const int contexts_before_attach = aac_test_context_creations();
            e->set_track(healthy, 0);
            bool decoded = false;
            for (int i = 0; i < 5000; ++i) {
                if (healthy->orig.first_missing(0, 9600) == 9600) {
                    decoded = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(decoded);
            healthy->info(&ti);
            CHECK(ti.error == 0);
            CHECK(aac_test_context_creations() > contexts_before_attach);
            CHECK(aac_test_lease_count() > 0);
            // Retire and wait for the decoder worker to actually destroy the per-track context.
            e->set_track(nullptr, 0);
            bool ctx_destroyed = false;
            for (int i = 0; i < 5000; ++i) {
                if (aac_test_lease_count() == 0 && aac_test_active_transforms() == 0 &&
                    aac_test_active_samples() == 0 && aac_test_active_buffers() == 0) {
                    ctx_destroyed = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ctx_destroyed);
            // Remove every cached PCM page so the reattach must decode fresh PCM (no cached shortcut).
            healthy->evict_range(0, 0);
            CHECK(healthy->orig.first_missing(0, 9600) == 0);
            const int contexts_before_reattach = aac_test_context_creations();
            e->set_track(healthy, 0);
            bool fresh = false;
            for (int i = 0; i < 5000; ++i) {
                if (healthy->orig.first_missing(0, 9600) == 9600) {
                    fresh = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(fresh);
            CHECK(aac_test_context_creations() > contexts_before_reattach);
            healthy->info(&ti);
            CHECK(ti.error == 0);
            e->stop();
            e->set_track(nullptr, 0);
        }
        // Ownership past engine destruction: the held ADTS track owns no MF/COM context and stays queryable;
        // releasing it closes its reader.
        {
            xc_track_info ti{};
            held_track->info(&ti);
            CHECK(ti.error == XC_ERR_STATE);
            CHECK(aac_test_lease_count() == 0 && aac_test_active_transforms() == 0);
            held_track.reset();
            CHECK(local_test::active_readers() == 0);
        }
    }

    // ---- MF missing: ADTS bit clears with LC, probe reports runtime missing, decode returns typed error ----
    {
        Bytes bytes = build_adts(aus, rate, channels, false);
        const std::wstring path = tmp.file(L"mfmissing.aac");
        CHECK(write_bytes(path, bytes));
        aac_test_set_factory_failure(true);
        const uint32_t m = xc_decoder_mask();
        CHECK((m & static_cast<uint32_t>(kDecoderAdtsLc)) == 0);
        CHECK((m & static_cast<uint32_t>(kDecoderMp4Lc)) == 0);
        xc_media_probe pb{};
        CHECK(probe_path(path, static_cast<int64_t>(bytes.size()), &pb) == kProbeRuntimeMissing);
        CHECK(pb.kind == 0);
        LocalReader r;
        CHECK(r.open_private(path.c_str(), static_cast<int64_t>(bytes.size())) == LocalStatus::Ok);
        {
            MtaThreadScope scope;
            LocalDecoder dec;
            CHECK(dec.open(r, kDecoderAdtsLc) == LocalStatus::Ok);
            CHECK(local_validate_decoder(dec) == LocalStatus::Runtime);
        }
        // G4/G5/G17 async contract: a compiled kind whose runtime capability is unavailable still returns a
        // handle whose worker publishes the typed runtime-missing cause (XC_ERR_STATE).
        {
            xc_engine* xe = xc_engine_create(48000, 0);
            CHECK(xe != nullptr);
            if (xe) {
                xc_track* t = xc_track_create_cached(xe, path.c_str(), static_cast<int64_t>(bytes.size()),
                                                     kDecoderAdtsLc);
                CHECK(t != nullptr);
                if (t) {
                    xc_track_info ti{};
                    CHECK(wait_ready(t, &ti));
                    CHECK(ti.header_ready == 0 && ti.error == XC_ERR_STATE);
                    xc_track_release(t);
                }
                xc_engine_destroy(xe);
            }
        }
        aac_test_set_factory_failure(false);
        (void)au_mono;
    }
#else
    report_skip_or_fail_suite("local ADTS index/MF gate (Windows only)");
#endif
}

// =====================================================================================================
static void test_ogg_opus_timeline() {
#if defined(_WIN32)
    using namespace xc;
    using namespace localmedia;
    using namespace localtest;
    CHECK(verify_required_capabilities("Ogg Opus timeline gate"));
    TempDir tmp;
    CHECK(tmp.ok);
    if (!tmp.ok) return;
    const uint32_t mask = xc_decoder_mask();
    CHECK((mask & static_cast<uint32_t>(kDecoderOggOpus)) != 0);

    OpusFixture fx = build_ogg_opus(2, 312, 0, 40, 2, 200, true, 0x51515151u, 128000.0);
    CHECK(!fx.bytes.empty() && fx.frames48 > 0 && fx.packets > 10);
    // Confirm the split-packet fixture really contains a continued page.
    {
        bool saw_cont = false;
        for (size_t off : ogg_page_offsets(fx.bytes)) {
            if (fx.bytes[off + 5] & 0x01) saw_cont = true;
        }
        CHECK(saw_cont);
    }
    const std::wstring path = tmp.file(L"tone.opus");
    CHECK(write_bytes(path, fx.bytes));

    std::vector<int16_t> reference;
    {
        LocalReader r;
        CHECK(r.open_private(path.c_str(), static_cast<int64_t>(fx.bytes.size())) == LocalStatus::Ok);
        // G14: sparse seek anchors are built during validation (2 s stream => anchors every 0.5 s).
        {
            OggStream vs;
            CHECK(ogg_parse_stream(r, 2, &vs) == LocalStatus::Ok);
            OggOpusInfo oi;
            CHECK(ogg_validate_opus(r, vs, &oi) == LocalStatus::Ok);
            CHECK(vs.anchors.size() >= 3 && vs.anchors.size() <= 8);
            CHECK(vs.anchors.front().sample == 0);
            CHECK(vs.anchors.front().page_offset > 0 && vs.anchors.front().body_offset > 27);
            CHECK(oi.granule_origin == 0);
            CHECK(oi.normalized_final_granule == fx.final_granule);
        }
        LocalDecoder dec;
        const LocalStatus oost = dec.open(r, kDecoderOggOpus);
        CHECK(oost == LocalStatus::Ok);
        CHECK(dec.kind() == kDecoderOggOpus);
        CHECK(dec.rate() == 48000 && dec.channels() == 2);
        CHECK(dec.length_frames48() == fx.frames48);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        CHECK(static_cast<int64_t>(decode_all(dec, fx.frames48, &reference)) == fx.frames48);
        CHECK(reference.size() == static_cast<size_t>(fx.frames48) * 2);
        CHECK(rms(reference) > 20.0);
        CHECK(channels_non_silent(reference, 0, static_cast<size_t>(fx.frames48), 5.0));
        CHECK(channels_non_silent(reference, 0, 256, 5.0));
        CHECK(channels_non_silent(reference, static_cast<size_t>(fx.frames48 - 256), 256, 5.0));

        // Random access seek: compare with sequential reference; 80 ms preroll gives convergent output.
        const int64_t positions[] = {0,
                                     12345,
                                     fx.frames48 / 2 + 333,
                                     fx.frames48 - 4000,
                                     777,
                                     fx.frames48 - 120,
                                     fx.frames48 / 3};
        for (int64_t pos : positions) {
            if (pos < 0 || pos >= fx.frames48) continue;
            CHECK(dec.seek(pos) == LocalStatus::Ok);
            const size_t n = static_cast<size_t>(std::min<int64_t>(960, fx.frames48 - pos));
            std::vector<int16_t> got(n * 2, 0);
            size_t produced = 0;
            CHECK(dec.read(got.data(), n, &produced) == LocalStatus::Ok && produced == n);
            if (pos == 0) {
                CHECK(std::memcmp(got.data(), reference.data(), n * 2 * sizeof(int16_t)) == 0);
            } else {
                // §3.3: >= 60 dB SNR after preroll against the aligned sequential reference window, full
                // precision with an exact bound (no rounded tolerance or minimum-sample floor).
                const WindowSnr snr = aligned_window_snr(got, 0, reference, static_cast<size_t>(pos), n);
                if (!snr_at_least_60db(snr)) {
                    std::printf("  opus seek SNR pos=%lld sig_rms=%.6f err_rms=%.6f\n", (long long)pos,
                                snr.signal_rms, snr.error_rms);
                }
                CHECK(snr.signal_rms > 20.0);  // explicit non-silence check
                CHECK(snr_at_least_60db(snr));
            }
        }
        // Repeated forward/backward seeks do not drift the remaining interval length and never double-subtract
        // pre-skip: after seeking to mid, reading to EOF must yield exactly length - mid frames.
        for (int round = 0; round < 5; ++round) {
            const int64_t target = (round % 2 == 0) ? (fx.frames48 / 4 + 99 * round) : (fx.frames48 * 3 / 4 - 37 * round);
            CHECK(dec.seek(target) == LocalStatus::Ok);
            std::vector<int16_t> tmpbuf(2048 * 2);
            int64_t total = 0;
            for (;;) {
                const size_t want = static_cast<size_t>(std::min<int64_t>(2048, fx.frames48 - target - total));
                if (want == 0) break;
                size_t produced = 0;
                const LocalStatus st = dec.read(tmpbuf.data(), want, &produced);
                if (st != LocalStatus::Ok || produced == 0) break;
                total += static_cast<int64_t>(produced);
            }
            CHECK(total == fx.frames48 - target);
        }
        // Seek to exact end -> clean EOF; beyond end -> explicit Eof.
        CHECK(dec.seek(fx.frames48) == LocalStatus::Ok);
        size_t produced = 9;
        int16_t one[2];
        CHECK(dec.read(one, 1, &produced) == LocalStatus::Eof && produced == 0);
        CHECK(dec.seek(fx.frames48 + 10) == LocalStatus::Eof);
        // EOS granular trim: exact decoded count from a seek near the trimmed tail.
        const int64_t tail = fx.frames48 - 150;
        CHECK(dec.seek(tail) == LocalStatus::Ok);
        std::vector<int16_t> tailbuf(200 * 2, 0);
        produced = 0;
        const LocalStatus tst = dec.read(tailbuf.data(), 200, &produced);
        CHECK(tst == LocalStatus::Ok && produced == 150);
        produced = 3;
        CHECK(dec.read(tailbuf.data(), 10, &produced) == LocalStatus::Eof && produced == 0);
    }
    {
        xc_media_probe pb{};
        CHECK(probe_path(path, static_cast<int64_t>(fx.bytes.size()), &pb) == kProbeOk);
        CHECK(pb.kind == kDecoderOggOpus && pb.rate == 48000 && pb.channels == 2 && pb.frames48 == fx.frames48);
    }

    // ---- Output gain (signed Q8 dB) applied once, including after seek ----
    {
        OpusFixture gz = build_ogg_opus(2, 312, -1536, 40, 2, 200, true, 0x51515151u, 128000.0);  // -6 dB
        CHECK(!gz.bytes.empty());
        const std::wstring gpath = tmp.file(L"gain.opus");
        CHECK(write_bytes(gpath, gz.bytes));
        LocalReader r;
        CHECK(r.open_private(gpath.c_str(), static_cast<int64_t>(gz.bytes.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(r, kDecoderOggOpus) == LocalStatus::Ok);
        std::vector<int16_t> gained;
        CHECK(static_cast<int64_t>(decode_all(dec, gz.frames48, &gained)) == gz.frames48);
        const double ratio = rms(gained) / std::max(1.0, rms(reference));
        CHECK(std::fabs(ratio - 0.5012) < 0.03);
        // Same gain after a seek (pre-skip still subtracted exactly once, gain kept).
        CHECK(dec.seek(gz.frames48 / 2) == LocalStatus::Ok);
        std::vector<int16_t> tail(960 * 2, 0);
        size_t produced = 0;
        CHECK(dec.read(tail.data(), 960, &produced) == LocalStatus::Ok && produced == 960);
        const size_t ref_off = static_cast<size_t>(gz.frames48 / 2) * 2;
        double sum_g = 0.0, sum_r = 0.0;
        for (size_t i = 0; i < 960 * 2; ++i) {
            sum_g += static_cast<double>(tail[i]) * tail[i];
            sum_r += static_cast<double>(reference[ref_off + i]) * reference[ref_off + i];
        }
        if (sum_r > 1.0) {
            const double got = std::sqrt(sum_g / 1920.0);
            const double want = std::sqrt(sum_r / 1920.0) * 0.5012;
            CHECK(std::fabs(got - want) <= want * 0.25 + 20.0);
        }
    }

    // ---- Malformed Ogg/Opus structures: corrupt signature never retries another decoder ----
    const std::wstring badpath = tmp.file(L"bad.opus");
    auto expect_bad = [&](const Bytes& b, LocalStatus want) {
        CHECK(write_bytes(badpath, b));
        LocalReader r;
        if (r.open_private(badpath.c_str(), static_cast<int64_t>(b.size())) != LocalStatus::Ok) {
            CHECK(want == LocalStatus::Invalid);
            return;
        }
        LocalDecoder dec;
        CHECK(dec.open(r, 0) == want);
        if (want == LocalStatus::Invalid) {
            xc_media_probe pb{};
            CHECK(probe_path(badpath, static_cast<int64_t>(b.size()), &pb) != kProbeOk);
            CHECK(pb.kind == 0);
        }
    };
    {
        const std::vector<size_t> offs = ogg_page_offsets(fx.bytes);
        CHECK(offs.size() >= 6);
        // CRC corruption of an audio page body.
        {
            Bytes b = fx.bytes;
            const size_t off = offs[3];
            const int nsegs = b[off + 26];
            const size_t body_start = off + 27 + static_cast<size_t>(nsegs);
            b[body_start] ^= 0x5A;
            expect_bad(b, LocalStatus::Invalid);
        }
        // Sequence discontinuity (recompute CRC so only the sequence rule fails).
        {
            Bytes b = fx.bytes;
            const size_t off = offs[4];
            uint32_t seq = static_cast<uint32_t>(b[off + 18]) | (static_cast<uint32_t>(b[off + 19]) << 8) |
                           (static_cast<uint32_t>(b[off + 20]) << 16) | (static_cast<uint32_t>(b[off + 21]) << 24);
            seq += 1;
            b[off + 18] = static_cast<uint8_t>(seq & 0xFF);
            b[off + 19] = static_cast<uint8_t>((seq >> 8) & 0xFF);
            b[off + 20] = static_cast<uint8_t>((seq >> 16) & 0xFF);
            b[off + 21] = static_cast<uint8_t>((seq >> 24) & 0xFF);
            ogg_refresh_crc(b, off);
            expect_bad(b, LocalStatus::Invalid);
        }
        // Illegal granule: audio page granule smaller than previous page granule.
        {
            Bytes b = fx.bytes;
            const size_t off = offs[4];
            const int64_t g = 1;
            for (int i = 0; i < 8; ++i) b[off + 6 + i] = static_cast<uint8_t>((static_cast<uint64_t>(g) >> (8 * i)) & 0xFF);
            ogg_refresh_crc(b, off);
            expect_bad(b, LocalStatus::Invalid);
        }
        // Truncated final page.
        {
            Bytes b = fx.bytes;
            b.resize(b.size() - 7);
            expect_bad(b, LocalStatus::Invalid);
        }
        // Chained/multiplexed second logical stream: append a second BOS stream.
        {
            Bytes b = fx.bytes;
            b.insert(b.end(), fx.bytes.begin(), fx.bytes.end());
            expect_bad(b, LocalStatus::Invalid);
        }
    }
    // OpusHead mapping family != 0 -> Unsupported; version != 1 -> Unsupported; truncated OpusTags -> Invalid.
    {
        auto build_custom = [&](const Bytes& head, const Bytes& tags, const Bytes& payload_packet, int64_t last_granule,
                                bool bad_cont) -> Bytes {
            Bytes out;
            uint32_t serial = 0x11223344u, seq = 0;
            Bytes p = make_ogg_page_packet(0x02, 0, serial, seq++, head);
            out.insert(out.end(), p.begin(), p.end());
            p = make_ogg_page_packet(0x00, 0, serial, seq++, tags);
            out.insert(out.end(), p.begin(), p.end());
            const uint8_t flags = bad_cont ? 0x01 : 0x04;
            p = make_ogg_page_packet(flags, last_granule, serial, seq++, payload_packet);
            out.insert(out.end(), p.begin(), p.end());
            return out;
        };
        Bytes payload(60, 0x11);
        payload[0] = 0xFC;  // CELT fullband 20 ms stereo, one frame
        const Bytes tags = opus_tags_packet();
        // Valid baseline custom stream to prove the builder.
        {
            Bytes okb = build_custom(opus_head_packet(2, 312, 0), tags, payload, 900, false);
            CHECK(write_bytes(badpath, okb));
            LocalReader r;
            CHECK(r.open_private(badpath.c_str(), static_cast<int64_t>(okb.size())) == LocalStatus::Ok);
            LocalDecoder d;
            CHECK(d.open(r, 0) == LocalStatus::Ok);
        }
        expect_bad(build_custom(opus_head_packet(2, 312, 0, 1, 1), tags, payload, 312 + 960, false),
                   LocalStatus::Unsupported);
        expect_bad(build_custom(opus_head_packet(2, 312, 0, 2, 0), tags, payload, 312 + 960, false),
                   LocalStatus::Unsupported);
        expect_bad(build_custom(opus_head_packet(3, 312, 0), tags, payload, 312 + 960, false),
                   LocalStatus::Unsupported);
        Bytes badtags = tags;
        badtags.resize(10);
        expect_bad(build_custom(opus_head_packet(2, 312, 0), badtags, payload, 312 + 960, false),
                   LocalStatus::Invalid);
        // Bad continuation flag: packet page marked continued without a previous open packet.
        expect_bad(build_custom(opus_head_packet(2, 312, 0), tags, payload, 312 + 960, true),
                   LocalStatus::Invalid);
        // Pre-skip >= final granule -> invalid empty presentation.
        OpusFixture tiny = build_ogg_opus(1, 312, 0, 20, 1, 0, false, 0x77777777u, 64000.0);
        CHECK(!tiny.bytes.empty());
        {
            Bytes b = tiny.bytes;
            const std::vector<size_t> offs = ogg_page_offsets(b);
            // Patch OpusHead pre-skip (bytes 10,11 of packet body; body starts at off0+28 for single segment).
            const size_t body = offs[0] + 27 + 1;
            b[body + 10] = 0xFF;
            b[body + 11] = 0xFF;
            ogg_refresh_crc(b, offs[0]);
            expect_bad(b, LocalStatus::Invalid);
        }
    }

    // ---- G13: 30 ms multi-frame packets, 80 ms packets, cropped granule origin, split tags and illegal
    // offsets ----
    {
        const std::wstring cpath = tmp.file(L"g13.opus");
        auto expect_open = [&](const Bytes& b, LocalStatus want) {
            CHECK(!b.empty());
            CHECK(write_bytes(cpath, b));
            LocalReader r;
            CHECK(r.open_private(cpath.c_str(), static_cast<int64_t>(b.size())) == LocalStatus::Ok);
            LocalDecoder d;
            CHECK(d.open(r, 0) == want);
            if (want != LocalStatus::Ok) {
                xc_media_probe pb{};
                CHECK(probe_path(cpath, static_cast<int64_t>(b.size()), &pb) != kProbeOk);
            }
        };
        auto decode_stream = [&](const Bytes& b, int channels, int64_t expect_len, std::vector<int16_t>* pcm) {
            CHECK(!b.empty());
            CHECK(write_bytes(cpath, b));
            LocalReader r;
            CHECK(r.open_private(cpath.c_str(), static_cast<int64_t>(b.size())) == LocalStatus::Ok);
            LocalDecoder d;
            const LocalStatus st = d.open(r, kDecoderOggOpus);
            CHECK(st == LocalStatus::Ok);
            if (st != LocalStatus::Ok) return;
            CHECK(d.rate() == 48000 && d.channels() == channels);
            CHECK(d.length_frames48() == expect_len);
            CHECK(local_validate_decoder(d) == LocalStatus::Ok);
            if (pcm) {
                pcm->clear();
                CHECK(static_cast<int64_t>(decode_all(d, expect_len, pcm)) == expect_len);
                CHECK(pcm->size() == static_cast<size_t>(expect_len) * 2);
                CHECK(rms(*pcm) > 20.0);
            }
            xc_media_probe pb{};
            CHECK(probe_path(cpath, static_cast<int64_t>(b.size()), &pb) == kProbeOk);
            CHECK(pb.kind == kDecoderOggOpus && pb.channels == channels && pb.frames48 == expect_len);
        };
        // 30 ms = three 10 ms frames in one code-3 VBR packet (duration 1440 samples, not a single-frame size).
        {
            std::vector<Bytes> raw = opus_encode_packets(2, 480, 6);
            CHECK(raw.size() == 6);
            std::vector<Bytes> pk;
            std::vector<int> dur;
            for (int i = 0; i < 2; ++i) {
                std::vector<Bytes> three = {raw[static_cast<size_t>(i * 3)], raw[static_cast<size_t>(i * 3 + 1)],
                                            raw[static_cast<size_t>(i * 3 + 2)]};
                Bytes p = opus_pack_code3(three);
                CHECK(!p.empty());
                CHECK(opus_packet_get_nb_samples(p.data(), static_cast<opus_int32>(p.size()), 48000) == 1440);
                pk.push_back(std::move(p));
                dur.push_back(1440);
            }
            OpusCustomOptions opt;
            opt.channels = 2;
            opt.pre_skip = 312;
            OpusFixture cf = build_ogg_opus_custom(pk, dur, 100, 0x30u, opt);
            const int64_t expect_len = 2880 - 100 - 312;
            decode_stream(cf.bytes, 2, expect_len, nullptr);
        }
        // 80 ms single-frame packets.
        {
            std::vector<Bytes> raw = opus_encode_packets(2, 3840, 3);
            CHECK(raw.size() == 3);
            std::vector<int> dur;
            for (const auto& p : raw) dur.push_back(opus_packet_get_nb_samples(p.data(), static_cast<opus_int32>(p.size()), 48000));
            CHECK(dur[0] == 3840);
            OpusCustomOptions opt;
            opt.channels = 2;
            opt.pre_skip = 312;
            OpusFixture cf = build_ogg_opus_custom(raw, dur, 200, 0x80u, opt);
            const int64_t expect_len = 3 * 3840 - 200 - 312;
            decode_stream(cf.bytes, 2, expect_len, nullptr);
        }
        // Cropped initial granule origin: identical decoded PCM and normalized length for origin 0 and > 0.
        {
            std::vector<Bytes> raw = opus_encode_packets(2, 1920, 5);
            CHECK(raw.size() == 5);
            std::vector<int> dur(5, 1920);
            OpusCustomOptions plain;
            plain.channels = 2;
            plain.pre_skip = 312;
            OpusFixture f0 = build_ogg_opus_custom(raw, dur, 200, 0x41u, plain);
            OpusCustomOptions crop = plain;
            crop.granule_origin = 7777;
            OpusFixture fc = build_ogg_opus_custom(raw, dur, 200, 0x42u, crop);
            const int64_t expect_len = 5 * 1920 - 200 - 312;
            std::vector<int16_t> p0, pc;
            decode_stream(f0.bytes, 2, expect_len, &p0);
            decode_stream(fc.bytes, 2, expect_len, &pc);
            CHECK(p0.size() == pc.size() && !p0.empty());
            CHECK(std::memcmp(p0.data(), pc.data(), p0.size() * sizeof(int16_t)) == 0);
            // Single EOS audio page with granule smaller than decoded samples (origin derived as 0) is valid.
            std::vector<Bytes> one = opus_encode_packets(2, 960, 1);
            CHECK(one.size() == 1);
            std::vector<int> one_dur(1, 960);
            OpusFixture f1 = build_ogg_opus_custom(one, one_dur, 200, 0x43u, plain);
            decode_stream(f1.bytes, 2, 960 - 200 - 312, nullptr);
            // Split OpusTags across two pages (finishes its own page) is valid.
            OpusCustomOptions split = plain;
            split.tags_split = true;
            OpusFixture fs = build_ogg_opus_custom(raw, dur, 200, 0x44u, split);
            decode_stream(fs.bytes, 2, expect_len, nullptr);
            // Illegal variants.
            OpusCustomOptions share = plain;
            share.tags_share_audio = true;
            expect_open(build_ogg_opus_custom(raw, dur, 200, 0x45u, share).bytes, LocalStatus::Invalid);
            OpusCustomOptions badtag = plain;
            badtag.tags_bad_granule = true;
            expect_open(build_ogg_opus_custom(raw, dur, 200, 0x46u, badtag).bytes, LocalStatus::Invalid);
            OpusCustomOptions cont = plain;
            cont.first_audio_continued = true;
            expect_open(build_ogg_opus_custom(raw, dur, 200, 0x47u, cont).bytes, LocalStatus::Invalid);
            OpusCustomOptions noeos = plain;
            noeos.no_eos = true;
            expect_open(build_ogg_opus_custom(raw, dur, 200, 0x48u, noeos).bytes, LocalStatus::Invalid);
            OpusCustomOptions small_gran = plain;
            small_gran.first_granule_too_small = true;
            expect_open(build_ogg_opus_custom(raw, dur, 200, 0x49u, small_gran).bytes, LocalStatus::Invalid);
            OpusCustomOptions big_eos = plain;
            big_eos.eos_granule_override = 5 * 1920 + 100;
            expect_open(build_ogg_opus_custom(raw, dur, 0, 0x4Au, big_eos).bytes, LocalStatus::Invalid);
            OpusCustomOptions low_eos = plain;
            low_eos.eos_granule_override = 5 * 1920 - 3000;  // below previous audio page granule
            expect_open(build_ogg_opus_custom(raw, dur, 0, 0x4Bu, low_eos).bytes, LocalStatus::Invalid);
            OpusCustomOptions huge_trim = plain;
            huge_trim.eos_granule_override = 5 * 1920 - 2500;  // end trim larger than last packet
            expect_open(build_ogg_opus_custom(raw, dur, 0, 0x4Cu, huge_trim).bytes, LocalStatus::Invalid);
            // G13 extreme granules: a first audio granule near INT64_MAX gives a huge positive origin; a
            // following non-EOS page must be rejected via normalized comparison without signed overflow.
            // Subsequent granules stay monotonic and CRCs are refreshed so ogg_parse_stream succeeds and the
            // rejection is proven to come from ogg_validate_opus (not the page monotonicity parser check).
            const int64_t kMaxI64 = 0x7fffffffffffffffLL;
            auto set_granule = [&](Bytes& b, size_t page_off, uint64_t g) {
                for (int i = 0; i < 8; ++i) {
                    b[page_off + 6 + static_cast<size_t>(i)] = static_cast<uint8_t>((g >> (8 * i)) & 0xFF);
                }
                ogg_refresh_crc(b, page_off);
            };
            auto expect_parse_ok_validate_invalid = [&](const Bytes& b) {
                CHECK(!b.empty());
                CHECK(write_bytes(cpath, b));
                LocalReader r;
                CHECK(r.open_private(cpath.c_str(), static_cast<int64_t>(b.size())) == LocalStatus::Ok);
                OggStream vs;
                CHECK(ogg_parse_stream(r, 2, &vs) == LocalStatus::Ok);
                OggOpusInfo oi;
                CHECK(ogg_validate_opus(r, vs, &oi) == LocalStatus::Invalid);
                LocalDecoder d;
                CHECK(d.open(r, 0) == LocalStatus::Invalid);
                xc_media_probe pb{};
                CHECK(probe_path(cpath, static_cast<int64_t>(b.size()), &pb) != kProbeOk);
            };
            {
                const std::vector<size_t> offs = ogg_page_offsets(f0.bytes);
                CHECK(offs.size() == 7);
                Bytes b = f0.bytes;
                set_granule(b, offs[2], static_cast<uint64_t>(kMaxI64 - 10));
                for (size_t i = 3; i < offs.size(); ++i) {
                    set_granule(b, offs[i], static_cast<uint64_t>(kMaxI64 - 10));
                }
                expect_parse_ok_validate_invalid(b);
            }
            {
                const std::vector<size_t> offs = ogg_page_offsets(f0.bytes);
                CHECK(offs.size() == 7);
                Bytes b = f0.bytes;
                set_granule(b, offs[2], static_cast<uint64_t>(kMaxI64 - 10));
                for (size_t i = 3; i < offs.size(); ++i) {
                    set_granule(b, offs[i], static_cast<uint64_t>(kMaxI64));
                }
                expect_parse_ok_validate_invalid(b);
            }
            {
                // Ogg granule with the unsigned high bit set (> INT64_MAX) is rejected at page read.
                const std::vector<size_t> offs = ogg_page_offsets(f0.bytes);
                Bytes b = f0.bytes;
                set_granule(b, offs[2], 0x8000000000000000ull);
                CHECK(write_bytes(cpath, b));
                {
                    LocalReader r;
                    CHECK(r.open_private(cpath.c_str(), static_cast<int64_t>(b.size())) == LocalStatus::Ok);
                    OggStream vs;
                    CHECK(ogg_parse_stream(r, 2, &vs) == LocalStatus::Invalid);
                }
                expect_open(b, LocalStatus::Invalid);
            }
        }
        // G14: high page count stream keeps sparse anchors and bounded index memory; seek near end is O(log n).
        {
            std::vector<Bytes> raw = opus_encode_packets(1, 480, 300);
            CHECK(raw.size() == 300);
            std::vector<int> dur(300, 480);
            OpusCustomOptions opt;
            opt.channels = 1;
            opt.pre_skip = 312;
            OpusFixture many = build_ogg_opus_custom(raw, dur, 0, 0x60u, opt);
            CHECK(!many.bytes.empty());
            const std::wstring mp = tmp.file(L"pages.opus");
            CHECK(write_bytes(mp, many.bytes));
            local_test::reset_stats();
            {
                LocalReader r;
                CHECK(r.open_private(mp.c_str(), static_cast<int64_t>(many.bytes.size())) == LocalStatus::Ok);
                {
                    OggStream vs;
                    CHECK(ogg_parse_stream(r, 2, &vs) == LocalStatus::Ok);
                    OggOpusInfo oi;
                    CHECK(ogg_validate_opus(r, vs, &oi) == LocalStatus::Ok);
                    CHECK(vs.anchors.size() >= 4 && vs.anchors.size() <= 12);
                    CHECK(vs.index_bytes() < 16384);
                }
                LocalDecoder d;
                CHECK(d.open(r, kDecoderOggOpus) == LocalStatus::Ok);
                CHECK(local_test::active_index_bytes() > 0);
                CHECK(local_test::peak_index_bytes() >= local_test::active_index_bytes());
                CHECK(local_test::peak_index_bytes() < 65536);
                const int64_t tail = d.length_frames48() - 700;
                CHECK(d.seek(tail) == LocalStatus::Ok);
                int16_t buf[400 * 2];
                size_t produced = 0;
                CHECK(d.read(buf, 400, &produced) == LocalStatus::Ok && produced == 400);
                CHECK(d.seek(d.length_frames48()) == LocalStatus::Ok);
                CHECK(local_test::active_opus_decoders() == 1);
            }
            CHECK(local_test::active_index_bytes() == 0);
            CHECK(local_test::active_opus_decoders() == 0);
            CHECK(local_test::active_readers() == 0);
            local_test::reset_stats();
        }
        // G14 continued pages: every audio page after the first is continued and finishes one packet while
        // starting the next. Anchors must be recorded inside those pages at their actual segment/body offsets
        // and near-EOF seeking must not replay from page zero (bounded preroll/page work).
        {
            OpusFixture cont = build_ogg_opus_continued_pages(1, 312, 1300, 0x61u);
            CHECK(!cont.bytes.empty() && cont.frames48 > 0);
            const std::vector<size_t> offs = ogg_page_offsets(cont.bytes);
            CHECK(offs.size() == 1303);
            int continued_pages = 0;
            for (size_t off : offs) continued_pages += (cont.bytes[off + 5] & 0x01) ? 1 : 0;
            CHECK(continued_pages == 1300);
            const std::wstring cp = tmp.file(L"continued.opus");
            CHECK(write_bytes(cp, cont.bytes));
            {
                LocalReader r;
                CHECK(r.open_private(cp.c_str(), static_cast<int64_t>(cont.bytes.size())) == LocalStatus::Ok);
                {
                    OggStream vs;
                    CHECK(ogg_parse_stream(r, 2, &vs) == LocalStatus::Ok);
                    OggOpusInfo oi;
                    CHECK(ogg_validate_opus(r, vs, &oi) == LocalStatus::Ok);
                    CHECK(vs.anchors.size() >= 20 && vs.anchors.size() <= 40);
                    bool mid_page_anchor = false;
                    for (size_t a = 0; a < vs.anchors.size(); ++a) {
                        const OggSeekAnchor& an = vs.anchors[a];
                        if (an.segment_offset > an.page_offset + 27) mid_page_anchor = true;
                        const size_t po = static_cast<size_t>(an.page_offset);
                        CHECK(po + 27 <= cont.bytes.size());
                        const int nsegs = cont.bytes[po + 26];
                        const int seg_index = static_cast<int>(an.segment_offset - (an.page_offset + 27));
                        CHECK(seg_index >= 0 && seg_index < nsegs);
                        const size_t body_start = po + 27 + static_cast<size_t>(nsegs);
                        size_t expect_body = body_start;
                        size_t total_body = 0;
                        for (int s = 0; s < nsegs; ++s) {
                            const size_t l = cont.bytes[po + 27 + static_cast<size_t>(s)];
                            if (s < seg_index) expect_body += l;
                            total_body += l;
                        }
                        CHECK(an.body_offset == static_cast<int64_t>(expect_body));
                        CHECK(an.segment_count == static_cast<uint16_t>(nsegs - seg_index));
                        CHECK(an.page_end == an.page_offset + 27 + static_cast<int64_t>(nsegs) +
                                                  static_cast<int64_t>(total_body));
                        if (seg_index > 0) CHECK(cont.bytes[po + 27 + static_cast<size_t>(seg_index - 1)] < 255);
                        if (a > 0) {
                            const int64_t gap = an.sample - vs.anchors[a - 1].sample;
                            CHECK(gap >= 24000 && gap <= 24000 + 5760);
                        }
                    }
                    CHECK(mid_page_anchor);
                    CHECK(vs.anchors.front().sample == 0);
                }
                LocalDecoder d;
                CHECK(d.open(r, kDecoderOggOpus) == LocalStatus::Ok);
                CHECK(d.length_frames48() == cont.frames48);
                CHECK(local_validate_decoder(d) == LocalStatus::Ok);
                const int64_t pages_before = local_test::ogg_pages_loaded();
                const int64_t tail = d.length_frames48() - 700;
                CHECK(d.seek(tail) == LocalStatus::Ok);
                int16_t buf[400 * 2];
                size_t produced = 0;
                CHECK(d.read(buf, 400, &produced) == LocalStatus::Ok && produced == 400);
                const int64_t pages_loaded = local_test::ogg_pages_loaded() - pages_before;
                if (pages_loaded >= 256) {
                    std::printf("  continued-page seek loaded %lld pages\n", (long long)pages_loaded);
                }
                CHECK(pages_loaded < 256);  // bounded preroll vs replaying 1300+ pages from page zero
            }
            CHECK(local_test::active_readers() == 0);
        }
        // G14 empty-page runs: accepted zero-segment granule -1 pages are bounded by admission + per-next
        // page/byte ceilings; an overlong run is rejected before scanning the whole file.
        {
            local_test::reset_stats();
            const int accepted_run = 48;
            OpusFixture er = build_ogg_opus_empty_pages(1, 312, 20, accepted_run, 0x62u);
            CHECK(!er.bytes.empty());
            const std::wstring ep = tmp.file(L"empty_run.opus");
            CHECK(write_bytes(ep, er.bytes));
            {
                LocalReader r;
                CHECK(r.open_private(ep.c_str(), static_cast<int64_t>(er.bytes.size())) == LocalStatus::Ok);
                const int64_t parse_before = local_test::ogg_pages_loaded();
                OggStream vs;
                CHECK(ogg_parse_stream(r, 2, &vs) == LocalStatus::Ok);
                const int64_t parsed_pages = local_test::ogg_pages_loaded() - parse_before;
                CHECK(parsed_pages >= accepted_run + 20 && parsed_pages <= accepted_run + 30);
                const int64_t validate_before = local_test::ogg_pages_loaded();
                OggOpusInfo oi;
                CHECK(ogg_validate_opus(r, vs, &oi) == LocalStatus::Ok);
                const int64_t validated_pages = local_test::ogg_pages_loaded() - validate_before;
                CHECK(validated_pages >= accepted_run + 20 && validated_pages <= accepted_run + 30);
                CHECK(!vs.anchors.empty() && vs.anchors.front().sample == 0);
                OggPacketReader pr(r, static_cast<int64_t>(er.bytes.size()));
                CHECK(pr.reset_anchor(vs.anchors.front()));
                std::vector<uint8_t> pkt;
                bool io = false;
                for (int i = 0; i < 19; ++i) {
                    CHECK(pr.next(&pkt, 1u << 20, &io));
                    CHECK(!io && !pkt.empty());
                }
                const int64_t read_before = local_test::ogg_pages_loaded();
                CHECK(pr.next(&pkt, 1u << 20, &io));
                CHECK(!io && !pkt.empty());
                const int64_t traversed = local_test::ogg_pages_loaded() - read_before;
                CHECK(traversed >= accepted_run + 1 && traversed <= accepted_run + 3);
            }
            CHECK(local_test::active_readers() == 0);
            const int oversized_run = 5000;
            OpusFixture bad = build_ogg_opus_empty_pages(1, 312, 20, oversized_run, 0x63u);
            CHECK(!bad.bytes.empty());
            const std::wstring ebad = tmp.file(L"empty_run_bad.opus");
            CHECK(write_bytes(ebad, bad.bytes));
            {
                LocalReader r;
                CHECK(r.open_private(ebad.c_str(), static_cast<int64_t>(bad.bytes.size())) == LocalStatus::Ok);
                const int64_t before = local_test::ogg_pages_loaded();
                OggStream vs;
                CHECK(ogg_parse_stream(r, 2, &vs) == LocalStatus::Invalid);
                const int64_t visited = local_test::ogg_pages_loaded() - before;
                CHECK(visited >= 65 && visited < 140);  // stops at the run admission ceiling, not over 5000 pages
                LocalDecoder d;
                const int64_t open_before = local_test::ogg_pages_loaded();
                CHECK(d.open(r, kDecoderOggOpus) == LocalStatus::Invalid);
                const int64_t open_visited = local_test::ogg_pages_loaded() - open_before;
                CHECK(open_visited < 140);
            }
            CHECK(local_test::active_readers() == 0);
            local_test::reset_stats();
        }
    }
#else
    report_skip_or_fail_suite("Ogg Opus timeline gate (Windows only)");
#endif
}

// =====================================================================================================
static void test_ogg_vorbis_gate() {
#if defined(_WIN32)
    using namespace xc;
    using namespace localmedia;
    using namespace localtest;
    CHECK(verify_required_capabilities("local Ogg Vorbis gate"));
    TempDir tmp;
    CHECK(tmp.ok);
    if (!tmp.ok) return;
    const uint32_t mask = xc_decoder_mask();
    const bool enabled = vorbis_compiled() && vorbis_self_test();
    if (!enabled) {
        // G17: XMUSIC_REQUIRE_FULL_RIG=1 requires the real Vorbis positive path; the distinct reduced build
        // (XCORE_WITH_VORBIS=OFF) keeps this unsupported branch.
        if (full_rig_required()) {
            std::printf("FAIL full-rig requires the Vorbis positive gate\n");
            CHECK(false);
        }
        CHECK((mask & static_cast<uint32_t>(kDecoderOggVorbis)) == 0);
        Bytes vb = build_ogg_vorbis(1, 48000, 9, 1024);
        const std::wstring path = tmp.file(L"unsupported.ogg");
        CHECK(write_bytes(path, vb));
        LocalReader r;
        CHECK(r.open_private(path.c_str(), static_cast<int64_t>(vb.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(r, kDecoderOggVorbis) == LocalStatus::Unsupported);
        CHECK(dec.open(r, 0) == LocalStatus::Unsupported);
        xc_media_probe pb{};
        CHECK(probe_path(path, static_cast<int64_t>(vb.size()), &pb) == kProbeUnsupported);
        return;
    }
    CHECK((mask & static_cast<uint32_t>(kDecoderOggVorbis)) != 0);

    // ---- 48 kHz mono minimal self-authored stream: 9 silent packets, EOS granule 1024 ----
    local_test::reset_stats();
    {
        Bytes vb = build_ogg_vorbis(1, 48000, 9, 1024);
        const std::wstring path = tmp.file(L"framed48.ogg");
        CHECK(write_bytes(path, vb));
        {
            LocalReader r;
            CHECK(r.open_private(path.c_str(), static_cast<int64_t>(vb.size())) == LocalStatus::Ok);
            LocalDecoder dec;
            CHECK(dec.open(r, kDecoderOggVorbis) == LocalStatus::Ok);
            CHECK(dec.kind() == kDecoderOggVorbis && dec.rate() == 48000 && dec.channels() == 1);
            CHECK(dec.length_frames48() == 1024);
            CHECK(local_test::active_mappings() == 1);
            CHECK(local_test::mapping_bytes() == static_cast<int64_t>(vb.size()));
            CHECK(local_test::active_vorbis_decoders() == 1);
            CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
            std::vector<int16_t> decoded;
            CHECK(static_cast<int64_t>(decode_all(dec, 1024, &decoded)) == 1024);
            CHECK(decoded.size() == 2048);
            int nonzero = 0;
            for (int16_t v : decoded) nonzero += v != 0 ? 1 : 0;
            CHECK(nonzero == 0);
            CHECK(dec.seek(500) == LocalStatus::Ok);
            int16_t buf[200 * 2];
            size_t produced = 0;
            CHECK(dec.read(buf, 200, &produced) == LocalStatus::Ok && produced == 200);
            CHECK(dec.seek(0) == LocalStatus::Ok);
            produced = 0;
            CHECK(dec.read(buf, 100, &produced) == LocalStatus::Ok && produced == 100);
            CHECK(dec.seek(1024) == LocalStatus::Ok);
            produced = 5;
            CHECK(dec.read(buf, 16, &produced) == LocalStatus::Eof && produced == 0);
            CHECK(dec.seek(1400) == LocalStatus::Eof);
        }
        CHECK(local_test::active_mappings() == 0);
        CHECK(local_test::active_vorbis_decoders() == 0);
        xc_media_probe pb{};
        CHECK(probe_path(path, static_cast<int64_t>(vb.size()), &pb) == kProbeOk);
        CHECK(pb.kind == kDecoderOggVorbis && pb.rate == 48000 && pb.channels == 1 && pb.frames48 == 1024);
        // Probe releases its mapping before returning.
        CHECK(local_test::active_mappings() == 0);
    }

    // ---- G11/G16: ffmpeg/libvorbis-generated non-silent streams (real setup tables + framing bit) ----
    {
        struct VorbisRealCase {
            const uint8_t* data;
            size_t size;
            int rate;
            int channels;
            int src_frames;
            const wchar_t* name;
        };
        const VorbisRealCase cases[] = {
            {kVorbisTone44Mono, kVorbisTone44MonoSize, 44100, 1, 11025, L"real44.ogg"},
            {kVorbisTone48Stereo, kVorbisTone48StereoSize, 48000, 2, 12000, L"real48.ogg"},
        };
        for (const auto& c : cases) {
            Bytes bytes(c.data, c.data + c.size);
            const std::wstring path = tmp.file(c.name);
            CHECK(write_bytes(path, bytes));
            const int64_t expect = floor_frames48(c.src_frames, c.rate);
            LocalReader r;
            CHECK(r.open_private(path.c_str(), static_cast<int64_t>(bytes.size())) == LocalStatus::Ok);
            LocalDecoder dec;
            CHECK(dec.open(r, kDecoderOggVorbis) == LocalStatus::Ok);
            CHECK(dec.kind() == kDecoderOggVorbis && dec.rate() == c.rate && dec.channels() == c.channels);
            CHECK(dec.length_frames48() == expect);
            CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
            std::vector<int16_t> ref;
            CHECK(static_cast<int64_t>(decode_all(dec, expect, &ref)) == expect);
            CHECK(ref.size() == static_cast<size_t>(expect) * 2);
            CHECK(rms(ref) > 100.0);
            double rms_l = 0.0, rms_r = 0.0;
            for (size_t i = 0; i + 1 < ref.size(); i += 2) {
                rms_l += static_cast<double>(ref[i]) * ref[i];
                rms_r += static_cast<double>(ref[i + 1]) * ref[i + 1];
            }
            CHECK(rms_l > 1.0 && rms_r > 1.0);
            if (c.channels == 2) {
                size_t diff = 0;
                for (size_t i = 0; i + 1 < ref.size(); i += 2) diff += std::abs(ref[i] - ref[i + 1]) > 4 ? 1 : 0;
                CHECK(diff > 100);
            }
            auto region_rms = [&](int64_t a, int64_t b) {
                double s = 0.0; size_t n = 0;
                for (int64_t i = a; i < b && i < static_cast<int64_t>(ref.size() / 2); ++i) {
                    s += static_cast<double>(ref[static_cast<size_t>(i) * 2]) * ref[static_cast<size_t>(i) * 2];
                    s += static_cast<double>(ref[static_cast<size_t>(i) * 2 + 1]) * ref[static_cast<size_t>(i) * 2 + 1];
                    n += 2;
                }
                return n ? std::sqrt(s / n) : 0.0;
            };
            CHECK(region_rms(0, 64) > 20.0);
            CHECK(region_rms(expect - 256, expect) > 20.0);
            const int64_t positions[] = {0, 137, expect / 2 + 5, expect - 500};
            for (int64_t pos : positions) {
                if (pos < 0 || pos >= expect) continue;
                CHECK(dec.seek(pos) == LocalStatus::Ok);
                const size_t n = static_cast<size_t>(std::min<int64_t>(480, expect - pos));
                std::vector<int16_t> got(n * 2, 0);
                size_t produced = 0;
                CHECK(dec.read(got.data(), n, &produced) == LocalStatus::Ok && produced == n);
                const WindowSnr snr = aligned_window_snr(got, 0, ref, static_cast<size_t>(pos), n);
                if (!snr_at_least_60db(snr)) {
                    std::printf("  vorbis seek SNR pos=%lld sig_rms=%.6f err_rms=%.6f\n", (long long)pos,
                                snr.signal_rms, snr.error_rms);
                }
                CHECK(snr.signal_rms > 20.0);
                CHECK(snr_at_least_60db(snr));
            }
            xc_media_probe pb{};
            CHECK(probe_path(path, static_cast<int64_t>(bytes.size()), &pb) == kProbeOk);
            CHECK(pb.kind == kDecoderOggVorbis && pb.rate == c.rate && pb.channels == c.channels &&
                  pb.frames48 == expect);
        }
    }

    // ---- 44.1 kHz stereo via A's absolute-grid converter (non-48k path) ----
    {
        const int granule = (12 - 1) * 128;  // 11 output blocks of 128 samples after the first packet
        const int64_t expect = floor_frames48(granule, 44100);
        Bytes vb = build_ogg_vorbis(2, 44100, 12, granule);
        const std::wstring path = tmp.file(L"silent44st.ogg");
        CHECK(write_bytes(path, vb));
        LocalReader r;
        CHECK(r.open_private(path.c_str(), static_cast<int64_t>(vb.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(r, kDecoderOggVorbis) == LocalStatus::Ok);
        CHECK(dec.rate() == 44100 && dec.channels() == 2 && dec.length_frames48() == expect);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        std::vector<int16_t> decoded;
        CHECK(static_cast<int64_t>(decode_all(dec, expect, &decoded)) == expect);
        int nonzero = 0;
        for (int16_t v : decoded) nonzero += v != 0 ? 1 : 0;
        CHECK(nonzero == 0);
        xc_media_probe pb{};
        CHECK(probe_path(path, static_cast<int64_t>(vb.size()), &pb) == kProbeOk);
        CHECK(pb.kind == kDecoderOggVorbis && pb.rate == 44100 && pb.channels == 2 && pb.frames48 == expect);
    }

    // ---- Malformed Vorbis: corrupt CRC, bare OggS garbage, renamed WAV (matching signature never retried) ----
    {
        Bytes vb = build_ogg_vorbis(1, 48000, 9, 1024);
        const std::vector<size_t> offs = ogg_page_offsets(vb);
        CHECK(offs.size() == 4);
        Bytes crc_bad = vb;
        const size_t last = offs[3];
        const int nsegs = crc_bad[last + 26];
        crc_bad[last + 27 + static_cast<size_t>(nsegs)] ^= 0x33;  // audio body byte
        const std::wstring p1 = tmp.file(L"crc.ogg");
        CHECK(write_bytes(p1, crc_bad));
        LocalReader r1;
        CHECK(r1.open_private(p1.c_str(), static_cast<int64_t>(crc_bad.size())) == LocalStatus::Ok);
        LocalDecoder d1;
        CHECK(d1.open(r1, kDecoderOggVorbis) == LocalStatus::Invalid);
        xc_media_probe pb1{};
        CHECK(probe_path(p1, static_cast<int64_t>(crc_bad.size()), &pb1) == kProbeInvalid);

        Bytes junk = {'O', 'g', 'g', 'S'};
        junk.resize(64, 0);
        const std::wstring p2 = tmp.file(L"magic.ogg");
        CHECK(write_bytes(p2, junk));
        LocalReader r2;
        CHECK(r2.open_private(p2.c_str(), static_cast<int64_t>(junk.size())) == LocalStatus::Ok);
        LocalDecoder d2;
        CHECK(d2.open(r2, kDecoderOggVorbis) == LocalStatus::Invalid);

        auto pcm = gen_pcm(1, 48000, 4800);
        Bytes wav = build_wav(pcm.data(), 1, 48000, 4800, 16, 1);
        const std::wstring p3 = tmp.file(L"renamed.ogg");
        CHECK(write_bytes(p3, wav));
        LocalReader r3;
        CHECK(r3.open_private(p3.c_str(), static_cast<int64_t>(wav.size())) == LocalStatus::Ok);
        LocalDecoder d3;
        CHECK(d3.open(r3, kDecoderOggVorbis) == LocalStatus::Invalid);
        // A WAV opened with auto-detect is still WAV (kind detection is by magic, never suffix).
        LocalDecoder d4;
        CHECK(d4.open(r3, 0) == LocalStatus::Ok && d4.kind() == kDecoderWav);

        // G11: CRC-valid Vorbis with the old malformed setup (zero framing bit) is rejected by the bounded
        // setup validator in both ogg_validate_vorbis and the full decoder/probe path.
        Bytes noframe = build_ogg_vorbis(1, 48000, 9, 1024, 0x12345678u, false);
        const std::wstring p4 = tmp.file(L"noframing.ogg");
        CHECK(write_bytes(p4, noframe));
        LocalReader rv;
        CHECK(rv.open_private(p4.c_str(), static_cast<int64_t>(noframe.size())) == LocalStatus::Ok);
        {
            OggStream vs;
            CHECK(ogg_parse_stream(rv, 3, &vs) == LocalStatus::Ok);  // CRCs/lacing/granules valid
            OggVorbisInfo vi;
            CHECK(ogg_validate_vorbis(vs, &vi) == LocalStatus::Invalid);
        }
        LocalReader r4;
        CHECK(r4.open_private(p4.c_str(), static_cast<int64_t>(noframe.size())) == LocalStatus::Ok);
        LocalDecoder d5;
        CHECK(d5.open(r4, kDecoderOggVorbis) == LocalStatus::Invalid);
        xc_media_probe pb_nf{};
        CHECK(probe_path(p4, static_cast<int64_t>(noframe.size()), &pb_nf) == kProbeInvalid);
        // Builder parity: the framed variant differs only by the mandatory setup framing bit + page CRC.
        Bytes framed = build_ogg_vorbis(1, 48000, 9, 1024);
        CHECK(framed.size() == noframe.size());
        const std::vector<size_t> foffs = ogg_page_offsets(framed);
        const std::vector<size_t> noffs = ogg_page_offsets(noframe);
        CHECK(foffs.size() == 4 && noffs.size() == 4);
        size_t differing = 0;
        for (size_t i = 0; i < framed.size(); ++i) differing += framed[i] != noframe[i] ? 1 : 0;
        CHECK(differing >= 1);
    }

    // ---- G15: mapped in-page fault (real EXCEPTION_IN_PAGE_ERROR raised inside the protected stb leaf
    // call, caught only by the mapped-fault SEH filter) maps to Io and releases the mapping/view promptly ----
    {
        Bytes vb = build_ogg_vorbis(1, 48000, 9, 1024);
        const std::wstring path = tmp.file(L"fault.ogg");
        CHECK(write_bytes(path, vb));
        local_test::reset_stats();
        LocalReader r;
        CHECK(r.open_private(path.c_str(), static_cast<int64_t>(vb.size())) == LocalStatus::Ok);
        {
            LocalDecoder dec;
            CHECK(dec.open(r, kDecoderOggVorbis) == LocalStatus::Ok);
            CHECK(local_test::active_mappings() == 1);
            local_test::set_vorbis_fault_after(1);
            int16_t buf[128 * 2];
            size_t produced = 0;
            const LocalStatus st = dec.read(buf, 128, &produced);
            CHECK(st == LocalStatus::Io);
            CHECK(produced == 0);
            CHECK(local_test::active_mappings() == 0);
            CHECK(local_test::active_vorbis_decoders() == 0);
        }
        local_test::set_vorbis_fault_after(0);
        CHECK(local_test::active_mappings() == 0);
    }

    // ---- G12: concurrent first opens, mask/self-test refreshes, probes and seeks on the shared stb table ----
    {
        Bytes sb = build_ogg_vorbis(1, 48000, 9, 1024);
        const std::wstring spath = tmp.file(L"stress.ogg");
        CHECK(write_bytes(spath, sb));
        local_test::reset_stats();
        constexpr int kThreads = 4;
        std::atomic<int> ready{0};
        std::atomic<bool> go{false};
        std::atomic<int> errors{0};
        std::vector<std::thread> ths;
        for (int t = 0; t < kThreads; ++t) {
            ths.emplace_back([&, t] {
                ready.fetch_add(1);
                while (!go.load(std::memory_order_acquire)) std::this_thread::yield();
                for (int it = 0; it < 12 && errors.load(std::memory_order_relaxed) == 0; ++it) {
                    const uint32_t m = xc_decoder_mask();
                    if ((m & static_cast<uint32_t>(kDecoderOggVorbis)) == 0) {
                        errors.fetch_add(1);
                        break;
                    }
                    LocalReader r;
                    if (r.open_private(spath.c_str(), static_cast<int64_t>(sb.size())) != LocalStatus::Ok) {
                        errors.fetch_add(1);
                        break;
                    }
                    LocalDecoder d;
                    if (d.open(r, kDecoderOggVorbis) != LocalStatus::Ok) {
                        errors.fetch_add(1);
                        break;
                    }
                    std::vector<int16_t> pcm;
                    if (static_cast<int64_t>(decode_all(d, 1024, &pcm)) != 1024) {
                        errors.fetch_add(1);
                        break;
                    }
                    if (d.seek((t * 97 + it * 31) % 800) != LocalStatus::Ok) {
                        errors.fetch_add(1);
                        break;
                    }
                    int16_t b[128 * 2];
                    size_t got = 0;
                    if (d.read(b, 128, &got) != LocalStatus::Ok || got != 128) {
                        errors.fetch_add(1);
                        break;
                    }
                    if ((it % 3) == 0) {
                        xc_media_probe pb{};
                        if (probe_path(spath, static_cast<int64_t>(sb.size()), &pb) != kProbeOk) {
                            errors.fetch_add(1);
                            break;
                        }
                    }
                }
            });
        }
        while (ready.load(std::memory_order_acquire) != kThreads) std::this_thread::yield();
        go.store(true, std::memory_order_release);
        for (auto& th : ths) th.join();
        CHECK(errors.load() == 0);
        CHECK(local_test::active_mappings() == 0);
        CHECK(local_test::active_vorbis_decoders() == 0);
        CHECK(local_test::active_readers() == 0);
        local_test::reset_stats();
    }

    // ---- G6/fix5: next-slot mapped Vorbis read blocked -> current uncached Vorbis seek/PCM still progresses.
    // The blocked mapped access is genuinely inside the next worker's read leaf and ignores cancellation until
    // released; the current slot shares no global Vorbis operation/CRC lock.
    {
        const int long_packets = 3900;
        const int64_t long_granule = static_cast<int64_t>(long_packets - 1) * 128;
        Bytes vlong = build_ogg_vorbis(1, 48000, long_packets, static_cast<int>(long_granule), 0x61u);
        const std::wstring vpath = tmp.file(L"isolate.ogg");
        CHECK(!vlong.empty());
        CHECK(write_bytes(vpath, vlong));
        local_test::reset_stats();
        {
            auto e = std::make_unique<Engine>(48000, 0);
            auto cur = std::make_shared<Track>(e->next_track_id(), e->shared(), vpath,
                                               static_cast<int64_t>(vlong.size()), kDecoderOggVorbis);
            auto nxt = std::make_shared<Track>(e->next_track_id(), e->shared(), vpath,
                                               static_cast<int64_t>(vlong.size()), kDecoderOggVorbis);
            xc_track_info ci{}, ni{};
            bool ready = false;
            for (int i = 0; i < 15000; ++i) {
                cur->info(&ci);
                nxt->info(&ni);
                if ((ci.header_ready || ci.error != 0) && (ni.header_ready || ni.error != 0)) {
                    ready = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ready && ci.header_ready == 1 && ci.error == 0);
            CHECK(ni.header_ready == 1 && ni.error == 0);
            const int64_t target = 480000;
            CHECK(cur->orig.first_missing(target, target + 200) == target);  // uncached tail
            // Pause the current worker at its dispatch snapshot so the next worker reaches the mapped-read gate first.
            local_test::decode_dispatch_gate_arm(true, kRoleCurrent);
            e->set_track(cur, target);
            CHECK(local_test::decode_dispatch_gate_wait_entered(5000));
            local_test::vorbis_mapped_gate_arm(true);
            e->set_next(nxt);
            const bool blocked = local_test::vorbis_mapped_gate_wait_entered(5000);
            CHECK(blocked);
            const int64_t reads_before = local_test::vorbis_reads();
            local_test::decode_dispatch_gate_release();
            local_test::decode_dispatch_gate_arm(false, kRoleCurrent);
            bool fresh = false;
            for (int i = 0; i < 5000 && blocked; ++i) {
                if (cur->orig.first_missing(target, target + 200) == target + 200) {
                    fresh = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(fresh);  // old global g_vorbis_mu starved this behind the blocked next-slot mapped read
            CHECK(local_test::vorbis_mapped_gate_entered());  // next-slot mapped read still blocked
            CHECK(local_test::vorbis_reads() > reads_before);
            cur->info(&ci);
            nxt->info(&ni);
            CHECK(ci.error == 0 && ni.error == 0);
            local_test::vorbis_mapped_gate_release();
            local_test::vorbis_mapped_gate_arm(false);
            for (int i = 0; i < 3000 && local_test::vorbis_mapped_gate_entered(); ++i) {
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            e->stop();
            e->set_track(nullptr, 0);
            e->set_next(nullptr);
        }
        // Always clear gates even if a CHECK above failed before the normal release path.
        local_test::vorbis_mapped_gate_release();
        local_test::vorbis_mapped_gate_arm(false);
        local_test::decode_dispatch_gate_release();
        local_test::decode_dispatch_gate_arm(false, kRoleCurrent);
        CHECK(local_test::active_mappings() == 0);
        CHECK(local_test::active_vorbis_decoders() == 0);
        CHECK(local_test::active_readers() == 0);
        local_test::reset_stats();
    }

    // ---- W3-G fix6 H4: blocked next-slot Vorbis prep open (mapped header/length discovery) must not
    // starve current-track seek/decode: fresh current PCM is required before the open gate is released.
    {
        const int long_packets = 3900;
        const int64_t long_granule = static_cast<int64_t>(long_packets - 1) * 128;
        Bytes vlong = build_ogg_vorbis(1, 48000, long_packets, static_cast<int>(long_granule), 0x62u);
        const std::wstring vpath = tmp.file(L"open_isolate.ogg");
        CHECK(!vlong.empty());
        CHECK(write_bytes(vpath, vlong));
        local_test::reset_stats();
        {
            auto e = std::make_unique<Engine>(48000, 0);
            auto cur = std::make_shared<Track>(e->next_track_id(), e->shared(), vpath,
                                               static_cast<int64_t>(vlong.size()), kDecoderOggVorbis);
            xc_track_info ci{};
            bool ready = false;
            for (int i = 0; i < 15000; ++i) {
                cur->info(&ci);
                if (ci.header_ready || ci.error != 0) {
                    ready = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ready && ci.header_ready == 1 && ci.error == 0);
            const int64_t target = 480000;
            CHECK(cur->orig.first_missing(target, target + 200) == target);  // uncached tail
            // Block the next track's preparation worker inside mapped Vorbis open/header parsing.
            local_test::vorbis_open_gate_arm(true);
            auto nxt = std::make_shared<Track>(e->next_track_id(), e->shared(), vpath,
                                               static_cast<int64_t>(vlong.size()), kDecoderOggVorbis);
            const bool open_blocked = local_test::vorbis_open_gate_wait_entered(5000);
            CHECK(open_blocked);
            // Pause current dispatch until the next open is already blocked, assign the next slot, detach it
            // and release the caller's reference while the open is still blocked. Retiring the track must not
            // block the current decoder worker joining its preparation thread.
            local_test::decode_dispatch_gate_arm(true, kRoleCurrent);
            CHECK(e->set_track(cur, target) == XC_OK);
            CHECK(local_test::decode_dispatch_gate_wait_entered(5000));
            CHECK(local_test::vorbis_open_gate_entered());
            const int64_t destroy_started_before = local_test::tracks_destroy_started();
            CHECK(e->set_next(nxt) == XC_OK);
            CHECK(e->set_next(nullptr) == XC_OK);
            std::weak_ptr<Track> wnxt = nxt;
            nxt.reset();
            local_test::decode_dispatch_gate_release();
            local_test::decode_dispatch_gate_arm(false, kRoleCurrent);
            bool destroy_started = false;
            for (int i = 0; i < 5000; ++i) {
                if (local_test::tracks_destroy_started() > destroy_started_before) {
                    destroy_started = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(destroy_started);  // destructor is now blocked joining the still-open prep worker
            CHECK(local_test::vorbis_open_gate_entered());
            // Require a second uncached seek AFTER destruction starts (the first target could have been
            // decoded before the worker reached its housekeeping/retirement pass).
            const int64_t target2 = 240000;
            CHECK(cur->orig.first_missing(target2, target2 + 200) == target2);
            CHECK(e->seek(target2) == XC_OK);
            bool fresh = false;
            for (int i = 0; i < 5000 && open_blocked; ++i) {
                if (cur->orig.first_missing(target2, target2 + 200) == target2 + 200) {
                    fresh = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(fresh);  // fresh decoder progress after retirement started while prep stayed blocked
            CHECK(local_test::vorbis_open_gate_entered());
            const int64_t destroyed_before_release = local_test::tracks_destroyed();
            local_test::vorbis_open_gate_release();
            local_test::vorbis_open_gate_arm(false);
            bool next_destroyed = false;
            for (int i = 0; i < 5000; ++i) {
                if (local_test::tracks_destroyed() > destroyed_before_release && wnxt.expired()) {
                    next_destroyed = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(next_destroyed);
            cur->info(&ci);
            CHECK(ci.error == 0);
            e->stop();
            e->set_track(nullptr, 0);
            e->set_next(nullptr);
        }
        local_test::vorbis_open_gate_release();
        local_test::vorbis_open_gate_arm(false);
        local_test::decode_dispatch_gate_release();
        local_test::decode_dispatch_gate_arm(false, kRoleCurrent);
        CHECK(local_test::active_mappings() == 0);
        CHECK(local_test::active_vorbis_decoders() == 0);
        CHECK(local_test::active_readers() == 0);
        local_test::reset_stats();
    }

    // ---- G4: transient self-test failure withdraws Vorbis from mask/probe with a typed runtime cause and
    // recovers fresh on the next probe/mask refresh (nothing is cached permanently) ----
    {
        Bytes vb(kVorbisTone44Mono, kVorbisTone44Mono + kVorbisTone44MonoSize);
        const std::wstring vp = tmp.file(L"transient.ogg");
        CHECK(write_bytes(vp, vb));
        local_test::set_vorbis_selftest_failure(true);
        const uint32_t m0 = xc_decoder_mask();
        CHECK((m0 & static_cast<uint32_t>(kDecoderOggVorbis)) == 0);
        CHECK((m0 & static_cast<uint32_t>(kDecoderOggOpus)) != 0);
        xc_media_probe pb{};
        CHECK(probe_path(vp, static_cast<int64_t>(vb.size()), &pb) == kProbeRuntimeMissing);
        {
            LocalReader r;
            CHECK(r.open_private(vp.c_str(), static_cast<int64_t>(vb.size())) == LocalStatus::Ok);
            LocalDecoder d;
            CHECK(d.open(r, kDecoderOggVorbis) == LocalStatus::Runtime);
        }
        {
            xc_engine* xe = xc_engine_create(48000, 0);
            CHECK(xe != nullptr);
            if (xe) {
                xc_track* t = xc_track_create_cached(xe, vp.c_str(), static_cast<int64_t>(vb.size()),
                                                     kDecoderOggVorbis);
                CHECK(t != nullptr);
                if (t) {
                    xc_track_info ti{};
                    CHECK(wait_ready(t, &ti));
                    CHECK(ti.header_ready == 0 && ti.error == XC_ERR_STATE);
                    xc_track_release(t);
                }
                xc_engine_destroy(xe);
            }
        }
        local_test::set_vorbis_selftest_failure(false);
        CHECK((xc_decoder_mask() & static_cast<uint32_t>(kDecoderOggVorbis)) != 0);
        CHECK(probe_path(vp, static_cast<int64_t>(vb.size()), &pb) == kProbeOk);
        {
            xc_engine* xe = xc_engine_create(48000, 0);
            CHECK(xe != nullptr);
            if (xe) {
                xc_track* t = xc_track_create_cached(xe, vp.c_str(), static_cast<int64_t>(vb.size()),
                                                     kDecoderOggVorbis);
                CHECK(t != nullptr);
                if (t) {
                    xc_track_info ti{};
                    CHECK(wait_ready(t, &ti));
                    CHECK(ti.header_ready == 1 && ti.error == 0);
                    CHECK(ti.duration_samples == floor_frames48(11025, 44100));
                    xc_track_release(t);
                }
                xc_engine_destroy(xe);
            }
        }
        CHECK(local_test::active_mappings() == 0 && local_test::active_vorbis_decoders() == 0 &&
              local_test::active_readers() == 0);
        local_test::reset_stats();
    }
#else
    report_skip_or_fail_suite("Ogg Vorbis gate (Windows only)");
#endif
}

static void test_local_handoff_and_delete() {
#if defined(_WIN32)
    using namespace xc;
    using namespace localmedia;
    using namespace localtest;
    CHECK(verify_required_capabilities("local handoff/delete gate"));
    TempDir tmp;
    CHECK(tmp.ok);
    if (!tmp.ok) return;

    const int aFrames = 48000 * 2 + 500;  // off-grid end at 48 kHz (partial final 960-frame block)
    auto aPcm = gen_pcm(2, 48000, aFrames);
    // Unique impulse marker past the 15 ms fade-in for active-EQ pipeline-delay measurement.
    aPcm[2400 * 2] = 30000;
    aPcm[2400 * 2 + 1] = -30000;
    Bytes aWav = build_wav(aPcm.data(), 2, 48000, aFrames, 16, 1);
    const int bRaw = 44100 * 2 + 317;  // 44.1 kHz mono with fractional 48 kHz end
    auto bPcm = gen_pcm(1, 44100, bRaw);
    bPcm[2205] = 30000;  // 2205 / 44100 = 0.05 s -> 48 kHz frame 2400 after resampling
    Bytes bWav = build_wav(bPcm.data(), 1, 44100, bRaw, 16, 1);
    const std::wstring aPath = tmp.file(L"A.wav");
    const std::wstring bPath = tmp.file(L"B.wav");
    CHECK(write_bytes(aPath, aWav));
    CHECK(write_bytes(bPath, bWav));
    const int64_t aLen = floor_frames48(aFrames, 48000);
    const int64_t bLen = floor_frames48(bRaw, 44100);
    CHECK(aLen % 960 != 0 && bLen % 960 != 0);
    const int64_t aSize = static_cast<int64_t>(aWav.size());
    const int64_t bSize = static_cast<int64_t>(bWav.size());

    // ---- Both slot orders through Engine decode/render pipeline, off-grid exact EOF, gapless promotion ----
    for (int order = 0; order < 2; ++order) {
        {
            auto e = std::make_unique<Engine>(48000, 0);
            const std::wstring& firstPath = order == 0 ? aPath : bPath;
            const std::wstring& secondPath = order == 0 ? bPath : aPath;
            const int64_t firstSize = order == 0 ? aSize : bSize;
            const int64_t secondSize = order == 0 ? bSize : aSize;
            const int64_t firstLen = order == 0 ? aLen : bLen;
            const int64_t secondLen = order == 0 ? bLen : aLen;
            auto first = std::make_shared<Track>(e->next_track_id(), e->shared(), firstPath, firstSize, kDecoderWav);
            auto second = std::make_shared<Track>(e->next_track_id(), e->shared(), secondPath, secondSize, kDecoderWav);
            e->set_track(first, 0);
            e->set_next(second);
            bool first_ok = false, second_ok = false;
            for (int i = 0; i < 20000; ++i) {
                xc_track_info ia{}, ib{};
                first->info(&ia);
                second->info(&ib);
                first_ok = ia.header_ready && ia.error == 0 && ia.duration_samples == firstLen &&
                           first->orig.first_missing(0, firstLen) == firstLen;
                second_ok = ib.header_ready && ib.error == 0 && ib.duration_samples == secondLen &&
                            second->orig.first_missing(0, secondLen) == secondLen;
                if (first_ok && second_ok) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(first_ok);
            CHECK(second_ok);
            // Non-WebM local tracks: cluster_at unavailable, init_size 0, next_fetch empty, feed rejected.
            int64_t off = 0, cs = 0, ce = 0, from = -1, to = -1;
            CHECK(first->cluster_at(0, &off, &cs, &ce) == XC_ERR_STATE);
            CHECK(first->init_size() == 0);
            CHECK(!first->next_fetch(65536, &from, &to));
            const uint8_t dummy[4] = {0, 0, 0, 0};
            CHECK(first->feed(0, dummy, 4) == XC_ERR_STATE);
            CHECK(!first->is_mp4() && first->is_local());
            // orig_read usable for later local processing without Focus.
            {
                int16_t pcm[960 * 2] = {};
                CHECK(first->orig_read(0, pcm, 960) == 960);
                int nonzero = 0;
                for (int i = 0; i < 960 * 2; ++i) nonzero += pcm[i] != 0 ? 1 : 0;
                CHECK(nonzero > 20);
                // Bounds: out-of-range read zero-fills if all in-bounds frames ready.
                int16_t tail[32 * 2] = {};
                CHECK(first->orig_read(firstLen - 16, tail, 32) == 32);
                for (int i = 16 * 2; i < 32 * 2; ++i) CHECK(tail[i] == 0);
            }
            // Sequential reference PCM for both tracks (source-rate decode -> absolute 48 kHz grid).
            std::vector<int16_t> ref1(static_cast<size_t>(firstLen) * 2), ref2(static_cast<size_t>(secondLen) * 2);
            CHECK(first->orig_read(0, ref1.data(), firstLen) == firstLen);
            CHECK(second->orig_read(0, ref2.data(), secondLen) == secondLen);
            auto run_gapless_render = [&](const char* label) {
                std::vector<float> out(2 * 960);
                std::vector<float> all;
                all.reserve(static_cast<size_t>(firstLen + secondLen + 1920) * 2);
                int changed = 0, ended = 0;
                int64_t changed_id = 0, ended_id = 0;
                int audible_blocks = 0;
                const int64_t total_frames = firstLen + secondLen;
                const int max_blocks = static_cast<int>((total_frames + 960) / 960) + 16;
                for (int block = 0; block < max_blocks && ended == 0; ++block) {
                    e->render(out.data(), 960);
                    int nz = 0;
                    for (float v : out) nz += std::fabs(v) > 1e-5f ? 1 : 0;
                    if (nz > 100) ++audible_blocks;
                    all.insert(all.end(), out.begin(), out.end());
                    xc_event ev{};
                    while (e->poll_event(&ev)) {
                        if (ev.type == XC_EV_TRACK_CHANGED) {
                            ++changed;
                            changed_id = ev.track_id;
                        } else if (ev.type == XC_EV_TRACK_ENDED) {
                            ++ended;
                            ended_id = ev.track_id;
                        }
                    }
                }
                CHECK(changed == 1);
                CHECK(ended == 1);
                CHECK(changed_id == second->id);
                CHECK(ended_id == second->id);
                CHECK(audible_blocks > 100);
                CHECK(all.size() >= static_cast<size_t>(total_frames) * 2);
                // Compare every rendered boundary sample from after the 15 ms fade-in through the exact last
                // sample of the second track: no dropped tail, inserted silence or stale EQ output.
                size_t mismatches = 0;
                for (int64_t i = 720; i < total_frames; ++i) {
                    double el, er;
                    if (i < firstLen) {
                        el = ref1[static_cast<size_t>(i) * 2] / 32768.0;
                        er = ref1[static_cast<size_t>(i) * 2 + 1] / 32768.0;
                    } else {
                        const int64_t j = i - firstLen;
                        el = ref2[static_cast<size_t>(j) * 2] / 32768.0;
                        er = ref2[static_cast<size_t>(j) * 2 + 1] / 32768.0;
                    }
                    const size_t o = static_cast<size_t>(i) * 2;
                    if (std::fabs(all[o] - el) > 1e-6f || std::fabs(all[o + 1] - er) > 1e-6f) {
                        if (mismatches < 4) {
                            std::printf("  render mismatch %s frame=%lld got=(%.6f,%.6f) want=(%.6f,%.6f)\n", label,
                                        (long long)i, all[o], all[o + 1], el, er);
                        }
                        ++mismatches;
                    }
                }
                if (mismatches != 0) std::printf("  render mismatches %s: %zu\n", label, mismatches);
                CHECK(mismatches == 0);
                e->render(out.data(), 960);
                for (float v : out) CHECK(std::fabs(v) < 1e-7f);
            };
            e->play(0);
            run_gapless_render("flat");
            e->stop();
            // Exact decoded interval (partial final block included) for both tracks.
            CHECK(first->orig.first_missing(0, firstLen) == firstLen);
            CHECK(second->orig.first_missing(0, secondLen) == secondLen);
            e->stop();
        }
        CHECK(local_test::active_readers() == 0);
        CHECK(local_test::active_opus_decoders() == 0);
        // Active EQ path in both slot orders for identity and nontrivial 64-tap FIRs: deterministic wet
        // readiness, measured pipeline delay, concatenated sequential-PCM FIR reference, exact boundary and
        // drained wet tail (fresh engine per FIR so the initial crossfade cannot contaminate the window).
        for (int fir = 0; fir < 2; ++fir) {
            {
                const std::vector<float> taps = active_eq_taps(fir == 0);
                auto e = std::make_unique<Engine>(48000, 0);
                const std::wstring& firstPath = order == 0 ? aPath : bPath;
                const std::wstring& secondPath = order == 0 ? bPath : aPath;
                const int64_t firstSize = order == 0 ? aSize : bSize;
                const int64_t secondSize = order == 0 ? bSize : aSize;
                const int64_t firstLen = order == 0 ? aLen : bLen;
                const int64_t secondLen = order == 0 ? bLen : aLen;
                auto first =
                    std::make_shared<Track>(e->next_track_id(), e->shared(), firstPath, firstSize, kDecoderWav);
                auto second =
                    std::make_shared<Track>(e->next_track_id(), e->shared(), secondPath, secondSize, kDecoderWav);
                int64_t len1 = 0, len2 = 0;
                std::vector<int16_t> r1, r2;
                // Tracks are not attached yet: decode them on the test thread so the mixer has the complete
                // sequential PCM available for the independent concatenated reference.
                decode_track_fully(*first, &len1, &r1);
                decode_track_fully(*second, &len2, &r2);
                CHECK(len1 == firstLen && len2 == secondLen);
                run_active_eq_case(*e, first, second, len1, len2, r1, r2, taps,
                                   fir == 0 ? (order == 0 ? "id-ab" : "id-ba")
                                            : (order == 0 ? "fir-ab" : "fir-ba"));
            }
            CHECK(local_test::active_readers() == 0);
            CHECK(local_test::active_opus_decoders() == 0);
        }
    }

    // ---- Public cached entry: synchronous argument checks, async typed errors, no fetch, origRead, owner checks ----
    {
        xc_engine* xe = xc_engine_create(48000, 0);
        CHECK(xe != nullptr);
        if (xe) {
            CHECK(xc_track_create_cached(xe, nullptr, 10, kDecoderWav) == nullptr);
            CHECK(xc_track_create_cached(xe, aPath.c_str(), 0, kDecoderWav) == nullptr);
            CHECK(xc_track_create_cached(xe, aPath.c_str(), (128ll << 20) + 1, kDecoderWav) == nullptr);
            CHECK(xc_track_create_cached(xe, aPath.c_str(), aSize, 1) == nullptr);  // WebM uses sparse loader
            CHECK(xc_track_create_cached(xe, aPath.c_str(), aSize, 2) == nullptr);  // MP4 uses sparse loader
            CHECK(xc_track_create_cached(xe, aPath.c_str(), aSize, 9999) == nullptr);
            CHECK(xc_track_create_cached(xe, aPath.c_str(), aSize, kDecoderMp4He) == nullptr);
            // G5: typed error causes survive the asynchronous worker and are visible before header_ready.
            auto expect_async_error = [&](const wchar_t* path, int64_t size, int kind, int want_code) {
                xc_track* tr = xc_track_create_cached(xe, path, size, kind);
                CHECK(tr != nullptr);
                if (!tr) return;
                xc_track_info ti{};
                bool saw_early = false;
                bool done = false;
                for (int i = 0; i < 15000; ++i) {
                    CHECK(xc_track_info_get(tr, &ti) == XC_OK);
                    if (ti.header_ready || ti.error != 0) { done = true; break; }
                    saw_early = true;
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(done);
                CHECK(ti.header_ready == 0 && ti.error == want_code);
                (void)saw_early;
                xc_track_release(tr);
            };
            // Wrong expected length -> async invalid format.
            expect_async_error(aPath.c_str(), aSize + 1, kDecoderWav, XC_ERR_FORMAT);
            // Wrong kind for a valid WAV signature -> async invalid, never retried.
            expect_async_error(aPath.c_str(), aSize, kDecoderFlac, XC_ERR_FORMAT);
            // Non-regular path (directory) rejected by worker with a typed error.
            {
                xc_track* td = xc_track_create_cached(xe, tmp.path.c_str(), 100, kDecoderWav);
                CHECK(td != nullptr);
                if (td) {
                    xc_track_info ti{};
                    CHECK(wait_ready(td, &ti));
                    CHECK(ti.header_ready == 0 && ti.error == XC_ERR_FORMAT);
                    xc_track_release(td);
                }
            }
            // Missing file -> distinguish I/O failure (-5) from invalid (-4) and runtime (-2).
            {
                const std::wstring missing = tmp.file(L"missing.wav");
                expect_async_error(missing.c_str(), 100, kDecoderWav, XC_ERR_IO);
                xc_media_probe pb{};
                CHECK(probe_path(missing, 100, &pb) == kProbeIo);
            }
            // Recognized unsupported container variant -> XC_ERR_UNSUPPORTED (-6).
            {
                const int frames = 4410;
                auto pcm = gen_pcm(1, 48000, frames);
                Bytes alaw = build_wav(pcm.data(), 1, 48000, frames, 16, 1);
                alaw[20] = 6;
                alaw[21] = 0;
                const std::wstring ap = tmp.file(L"unsupported.wav");
                CHECK(write_bytes(ap, alaw));
                expect_async_error(ap.c_str(), static_cast<int64_t>(alaw.size()), kDecoderWav, XC_ERR_UNSUPPORTED);
                xc_media_probe pb{};
                CHECK(probe_path(ap, static_cast<int64_t>(alaw.size()), &pb) == kProbeUnsupported);
            }
            // Hardlink alias rejected by native open path (invalid), writer open denies write sharing (I/O).
            {
                const std::wstring alias = tmp.file(L"alias.wav");
                CHECK(CreateHardLinkW(alias.c_str(), aPath.c_str(), nullptr) != 0);
                xc_media_probe pb{};
                CHECK(probe_path(alias, aSize, &pb) == kProbeInvalid);
                expect_async_error(alias.c_str(), aSize, kDecoderWav, XC_ERR_FORMAT);
                DeleteFileW(alias.c_str());
                HANDLE wh = CreateFileW(aPath.c_str(), GENERIC_WRITE,
                                        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr, OPEN_EXISTING,
                                        FILE_ATTRIBUTE_NORMAL, nullptr);
                CHECK(wh != INVALID_HANDLE_VALUE);
                if (wh != INVALID_HANDLE_VALUE) {
                    xc_media_probe pbw{};
                    CHECK(probe_path(aPath, aSize, &pbw) == kProbeIo);
                    expect_async_error(aPath.c_str(), aSize, kDecoderWav, XC_ERR_IO);
                    CloseHandle(wh);
                }
            }
            // Foreign engine track handle rejected (owner identity check).
            {
                xc_engine* xe2 = xc_engine_create(48000, 0);
                CHECK(xe2 != nullptr);
                if (xe2) {
                    xc_track* t2 = xc_track_create_cached(xe2, aPath.c_str(), aSize, kDecoderWav);
                    CHECK(t2 != nullptr);
                    if (t2) {
                        xc_track_info ti{};
                        CHECK(wait_ready(t2, &ti));
                        CHECK(ti.header_ready == 1 && ti.error == 0);
                        CHECK(xc_engine_set_track(xe, t2, 0) == XC_ERR_ARG);
                        CHECK(xc_engine_set_next(xe, t2) == XC_ERR_ARG);
                        xc_track_release(t2);
                    }
                    xc_engine_destroy(xe2);
                }
            }
            // Valid public entry: ready metadata, no nextFetch, origRead after decoder_main decode.
            xc_track* t = xc_track_create_cached(xe, aPath.c_str(), aSize, kDecoderWav);
            CHECK(t != nullptr);
            if (t) {
                xc_track_info ti{};
                CHECK(wait_ready(t, &ti));
                CHECK(ti.header_ready == 1 && ti.error == 0);
                CHECK(ti.channels == 2 && ti.sample_rate == 48000);
                CHECK(ti.duration_samples == aLen);
                CHECK(ti.content_length == aSize);
                CHECK(ti.pre_skip == 0 && ti.clusters == 0);
                int64_t from = -1, to = -1;
                CHECK(xc_track_next_fetch(t, 65536, &from, &to) == 0);
                int64_t off = 0, cs = 0, ce = 0;
                CHECK(xc_track_cluster_at(t, 0, &off, &cs, &ce) == XC_ERR_STATE);
                CHECK(xc_track_init_size(t) == 0);
                const uint8_t dummy[4] = {0, 0, 0, 0};
                CHECK(xc_track_feed(t, 0, dummy, 4) == XC_ERR_STATE);
                CHECK(xc_engine_set_track(xe, t, 0) == XC_OK);
                int16_t pcm[960 * 2] = {};
                int got = 0;
                for (int i = 0; i < 15000 && got == 0; ++i) {
                    got = static_cast<int>(xc_track_orig_read(t, 0, pcm, 960));
                    if (got == 0) std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(got == 960);
                int nonzero = 0;
                for (int i = 0; i < 960 * 2; ++i) nonzero += pcm[i] != 0 ? 1 : 0;
                CHECK(nonzero > 20);
                xc_track_release(t);
            }
            // G16: release racing preparation (never attached): immediate release cancels/joins the
            // preparation worker so the reader count returns to its pre-race baseline synchronously.
            const int reader_baseline = local_test::active_readers();
            const auto race0 = std::chrono::steady_clock::now();
            for (int i = 0; i < 120; ++i) {
                xc_track* rt = xc_track_create_cached(xe, aPath.c_str(), aSize, kDecoderWav);
                CHECK(rt != nullptr);
                if (!rt) break;
                xc_track_release(rt);
                CHECK(local_test::active_readers() == reader_baseline);
            }
            CHECK(std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - race0)
                      .count() < 4000);
            CHECK(xc_engine_set_track(xe, nullptr, 0) == XC_OK);
            xc_engine_destroy(xe);
        }
        CHECK(local_test::active_readers() == 0);
    }

    // ---- G3: injected allocation failures during probe, store setup and playback stay bounded; a sibling
    // track/decoder remains usable ----
    {
        xc_media_probe pb{};
        local_test::reset_stats();
        local_test::fail_next_local_playback(true);
        CHECK(probe_path(aPath, aSize, &pb) == kProbeRuntimeMissing);
        CHECK(pb.kind == 0);
        CHECK(local_test::active_readers() == 0 && local_test::active_mappings() == 0);
        CHECK(probe_path(aPath, aSize, &pb) == kProbeOk && pb.frames48 == aLen);
        xc_engine* xe = xc_engine_create(48000, 0);
        CHECK(xe != nullptr);
        if (xe) {
            local_test::fail_next_track_store_init(true);
            xc_track* bad = xc_track_create_cached(xe, aPath.c_str(), aSize, kDecoderWav);
            CHECK(bad != nullptr);
            if (bad) {
                xc_track_info ti{};
                CHECK(wait_ready(bad, &ti));
                CHECK(ti.header_ready == 0 && ti.error == XC_ERR_STATE);
                xc_track_release(bad);
            }
            CHECK(local_test::active_readers() == 0);
            xc_track* tbad = xc_track_create_cached(xe, aPath.c_str(), aSize, kDecoderWav);
            xc_track* tgood = xc_track_create_cached(xe, bPath.c_str(), bSize, kDecoderWav);
            CHECK(tbad != nullptr && tgood != nullptr);
            if (tbad && tgood) {
                xc_track_info ti{};
                CHECK(wait_ready(tbad, &ti));
                CHECK(ti.header_ready == 1 && ti.error == 0);
                CHECK(wait_ready(tgood, &ti));
                CHECK(ti.header_ready == 1 && ti.error == 0);
                local_test::fail_next_local_playback(true);
                CHECK(xc_engine_set_track(xe, tbad, 0) == XC_OK);
                bool failed = false;
                for (int i = 0; i < 3000; ++i) {
                    CHECK(xc_track_info_get(tbad, &ti) == XC_OK);
                    if (ti.error != 0) {
                        failed = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(failed && ti.error == XC_ERR_STATE);
                CHECK(xc_engine_set_track(xe, tgood, 0) == XC_OK);
                bool good_ok = false;
                int16_t pcm[960 * 2] = {};
                for (int i = 0; i < 5000; ++i) {
                    if (xc_track_orig_read(tgood, 0, pcm, 960) == 960) {
                        good_ok = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(good_ok);
                xc_engine_set_track(xe, nullptr, 0);
                xc_track_release(tbad);
                xc_track_release(tgood);
            }
            xc_engine_destroy(xe);
        }
        CHECK(local_test::active_readers() == 0);
        local_test::reset_stats();
    }

    // ---- G20: delayed next-slot publication at the handoff boundary ----
    {
        auto e = std::make_unique<Engine>(48000, 0);
        const int64_t curLen = 3000;
        auto cur = std::make_shared<Track>(e->next_track_id(), e->shared(), curLen * 2, 0);
        cur->orig.init(curLen + 48000);
        std::vector<int16_t> curPcm(static_cast<size_t>(curLen) * 2, 8000);
        CHECK(cur->orig.write(0, curPcm.data(), curLen));
        cur->orig.set_end(curLen);
        cur->end_samples.store(curLen, std::memory_order_release);
        cur->ready.store(true, std::memory_order_release);
        auto next = std::make_shared<Track>(e->next_track_id(), e->shared(), 16384, 0);
        next->orig.init(8192);
        // next starts unready with zero duration and no PCM.
        e->set_track(cur, 0);
        e->set_next(next);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(960 * 2, 0.f);
        int changed = 0, ended = 0;
        int64_t changed_id = 0, ended_id = 0;
        auto drain_events = [&] {
            xc_event ev{};
            while (e->poll_event(&ev)) {
                if (ev.type == XC_EV_TRACK_CHANGED) {
                    ++changed;
                    changed_id = ev.track_id;
                } else if (ev.type == XC_EV_TRACK_ENDED) {
                    ++ended;
                    ended_id = ev.track_id;
                }
            }
        };
        auto render_blocks = [&](int n) {
            float peak = 0.f;
            for (int i = 0; i < n; ++i) {
                e->render(out.data(), 960);
                for (float v : out) peak = std::max(peak, std::fabs(v));
                drain_events();
            }
            return peak;
        };
        // Current ends while next is unready: buffering pause, no promotion/end event.
        (void)render_blocks(8);
        xc_engine_status st{};
        e->status(&st);
        CHECK(changed == 0 && ended == 0);
        CHECK(st.track_id == cur->id);
        CHECK(st.buffering == 1);
        // Phase A: stale-read interleaving model (ready observed while duration is still zero). Ready must
        // never be acted on before a positive declared end is acquired.
        next->ready.store(true, std::memory_order_release);
        float peak = render_blocks(4);
        e->status(&st);
        CHECK(changed == 0 && ended == 0);
        CHECK(st.track_id == cur->id);
        CHECK(st.buffering == 1);
        CHECK(peak < 1e-7f);
        // Phase B: positive duration with no decoded PCM => still no promotion.
        next->orig.set_end(4096);
        next->end_samples.store(4096, std::memory_order_release);
        peak = render_blocks(4);
        e->status(&st);
        CHECK(changed == 0 && ended == 0);
        CHECK(st.track_id == cur->id);
        CHECK(st.buffering == 1);
        CHECK(peak < 1e-7f);
        // Phase C: partial PCM below the required 4096-frame head => still no promotion.
        std::vector<int16_t> nextPcm(static_cast<size_t>(4096) * 2, 8000);
        CHECK(next->orig.write(0, nextPcm.data(), 3840));
        peak = render_blocks(3);
        e->status(&st);
        CHECK(changed == 0 && ended == 0);
        CHECK(st.track_id == cur->id);
        CHECK(st.buffering == 1);
        CHECK(peak < 1e-7f);
        // Completing the required head promotes exactly once with the correct ID and audible PCM.
        CHECK(next->orig.write(3840, nextPcm.data() + 3840 * 2, 256));
        e->render(out.data(), 960);
        drain_events();
        CHECK(changed == 1 && changed_id == next->id);
        CHECK(ended == 0);
        e->status(&st);
        CHECK(st.track_id == next->id);
        const float expect = 8000.f / 32768.f;
        for (int i = 0; i < 960; ++i) {
            CHECK(std::fabs(out[i * 2] - expect) < 1e-5f);
            CHECK(std::fabs(out[i * 2 + 1] - expect) < 1e-5f);
        }
        // Continue to the exact end: one TRACK_ENDED for next, no extra changes.
        for (int i = 0; i < 20 && ended == 0; ++i) {
            e->render(out.data(), 960);
            drain_events();
        }
        CHECK(changed == 1 && ended == 1 && ended_id == next->id);
        e->stop();
    }

    // ---- G6: actual blocked backend read: control polling and predecoded current playback keep progressing,
    // a new seek cancels the obsolete backend read through the assignment generation, rapid replacement and
    // shutdown during an in-progress read stay bounded with zero leaked local resources ----
    {
        {
            auto e = std::make_unique<Engine>(48000, 0);
            auto t = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
            xc_track_info ti{};
            for (int i = 0; i < 15000; ++i) {
                t->info(&ti);
                if (ti.header_ready || ti.error != 0) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ti.header_ready == 1 && ti.error == 0);
            // Predecode 1.5 s on the test thread, then block the next actual backend read in the decoder worker.
            for (int i = 0; i < 100 && t->orig.first_missing(0, 72000) < 72000; ++i) {
                (void)t->decode_some(0, 72000, 50, nullptr);
            }
            CHECK(t->orig.first_missing(0, 72000) == 72000);
            // WAV reads can overproduce past 72,000 frames (e.g. 4,096-frame chunks); remember the exact
            // prefill end so post-seek assertions require genuinely new PCM rather than prefill residue.
            const int64_t prefill_end = t->orig.first_missing(72000, aLen);
            CHECK(prefill_end < aLen);
            local_test::read_gate_arm(true);
            e->set_track(t, 0);
            CHECK(e->play(0) == XC_OK);
            CHECK(local_test::read_gate_wait_entered(5000));
            const auto t0 = std::chrono::steady_clock::now();
            for (int i = 0; i < 200; ++i) {
                xc_track_info q{};
                t->info(&q);
                int64_t f = -1, to = -1;
                CHECK(!t->next_fetch(65536, &f, &to));
            }
            const auto poll_ms =
                std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
            CHECK(poll_ms < 250);
            // Current playback progresses from already decoded PCM while the backend read is blocked.
            std::vector<float> out(960 * 2, 0.f);
            int audible_blocks = 0;
            for (int b = 0; b < 4; ++b) {
                e->render(out.data(), 960);
                bool audible = false;
                for (float v : out) audible = audible || std::fabs(v) > 1e-5f;
                if (audible) ++audible_blocks;
            }
            CHECK(audible_blocks >= 3);
            xc_engine_status st{};
            e->status(&st);
            CHECK(st.frames_played >= 4 * 960 - 720);
            CHECK(st.cursor >= 4 * 960);
            // A new seek bumps the assignment generation; the blocked read must abort promptly and the worker
            // must resume decoding the new window without marking a spurious error.
            const auto seek_t0 = std::chrono::steady_clock::now();
            CHECK(e->seek(0) == XC_OK);
            bool aborted = false;
            for (int i = 0; i < 3000; ++i) {
                if (!local_test::read_gate_entered()) {
                    aborted = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(aborted);
            const auto abort_ms =
                std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - seek_t0)
                    .count();
            CHECK(abort_ms < 1500);
            local_test::read_gate_release();
            local_test::read_gate_arm(false);
            bool progressed = false;
            for (int i = 0; i < 5000; ++i) {
                if (t->orig.first_missing(72000, aLen) > prefill_end) {
                    progressed = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(progressed);
            t->info(&ti);
            CHECK(ti.error == 0);
            e->stop();
            e->set_track(nullptr, 0);
        }
        CHECK(local_test::active_readers() == 0);
        {
            // Slow next-slot backend read must not stall current playback/control calls; replacing the next
            // slot cancels the obsolete read through the assignment generation.
            auto e = std::make_unique<Engine>(48000, 0);
            auto cur = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
            auto nxt = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
            xc_track_info ci{}, ni{};
            bool ready = false;
            for (int i = 0; i < 15000; ++i) {
                cur->info(&ci);
                nxt->info(&ni);
                if ((ci.header_ready || ci.error != 0) && (ni.header_ready || ni.error != 0)) {
                    ready = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ready && ci.header_ready == 1 && ci.error == 0);
            CHECK(ni.header_ready == 1 && ni.error == 0);
            for (int i = 0; i < 100 && cur->orig.first_missing(0, aLen) < aLen; ++i) {
                (void)cur->decode_some(0, aLen, 50, nullptr);
            }
            CHECK(cur->orig.first_missing(0, aLen) == aLen);
            local_test::read_gate_arm(true);
            e->set_track(cur, 0);
            CHECK(e->play(0) == XC_OK);
            e->set_next(nxt);
            CHECK(local_test::read_gate_wait_entered(5000));  // decoder worker blocked in next-slot read
            const auto t0 = std::chrono::steady_clock::now();
            for (int i = 0; i < 200; ++i) {
                xc_track_info q{};
                cur->info(&q);
                int64_t f = -1, to = -1;
                CHECK(!cur->next_fetch(65536, &f, &to));
            }
            CHECK(std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count() <
                  250);
            std::vector<float> out(960 * 2, 0.f);
            float peak = 0.f;
            for (int b = 0; b < 4; ++b) {
                e->render(out.data(), 960);
                for (float v : out) peak = std::max(peak, std::fabs(v));
            }
            CHECK(peak > 1e-5f);
            xc_engine_status st{};
            e->status(&st);
            CHECK(st.cursor >= 3 * 960);
            const auto cancel_t0 = std::chrono::steady_clock::now();
            e->set_next(nullptr);
            bool aborted = false;
            for (int i = 0; i < 3000; ++i) {
                if (!local_test::read_gate_entered()) {
                    aborted = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(aborted);
            CHECK(std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - cancel_t0)
                      .count() < 1500);
            local_test::read_gate_release();
            local_test::read_gate_arm(false);
            xc_track_info after{};
            nxt->info(&after);
            CHECK(after.error == 0);
            cur->info(&after);
            CHECK(after.error == 0);
            e->stop();
            e->set_track(nullptr, 0);
        }
        CHECK(local_test::active_readers() == 0);
        {
            // Rapid current/next replacement and seeks: final slot pair still decodes cleanly.
            auto e = std::make_unique<Engine>(48000, 0);
            auto t = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
            xc_track_info ti{};
            for (int i = 0; i < 15000; ++i) {
                t->info(&ti);
                if (ti.header_ready || ti.error != 0) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ti.header_ready == 1 && ti.error == 0);
            for (int i = 0; i < 60; ++i) {
                if (i % 3 == 0) {
                    e->set_track(t, (i * 37) % 1000);
                    e->seek((i * 97) % 1000);
                } else if (i % 2 == 0) {
                    e->set_track(t, (i * 37) % 1000);
                }
            }
            e->set_track(t, 0);
            bool decoded = false;
            for (int i = 0; i < 5000; ++i) {
                if (t->orig.first_missing(0, 9600) == 9600) {
                    decoded = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(decoded);
            e->stop();
            e->set_track(nullptr, 0);
        }
        {
            // Retirement boundary acknowledgement: after detaching, wait for the decoder worker to actually
            // retire/destroy the local Track (resources closed) instead of relying on a fixed sleep.
            const int64_t destroyed_before = local_test::tracks_destroyed();
            auto e = std::make_unique<Engine>(48000, 0);
            auto a = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
            xc_track_info ti{};
            for (int i = 0; i < 15000; ++i) {
                a->info(&ti);
                if (ti.header_ready || ti.error != 0) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ti.header_ready == 1 && ti.error == 0);
            e->set_track(a, 0);
            a.reset();  // engine held_ holds the only remaining reference
            e->set_track(nullptr, 0);
            bool retired = false;
            for (int i = 0; i < 3000; ++i) {
                if (local_test::tracks_destroyed() > destroyed_before) {
                    retired = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(retired);
            CHECK(local_test::active_readers() == 0);
        }
        {
            // G6: next-slot isolation + current seek invalidation across deterministic dispatch barrier.
            // Next worker remains blocked in a sticky (uncancellable until released) read while the current
            // worker is paused after its dispatch snapshot. A current seek invalidates that stale current
            // snapshot and the next-slot work, but fresh uncached current PCM must appear at the new offset
            // before the next read is released or the next track replaced.
            const int64_t long_frames = 48000 * 6;
            auto long_pcm = gen_pcm(2, 48000, static_cast<int>(long_frames));
            Bytes long_wav = build_wav(long_pcm.data(), 2, 48000, static_cast<int>(long_frames), 16, 1);
            const std::wstring long_path = tmp.file(L"seek_fresh.wav");
            CHECK(write_bytes(long_path, long_wav));
            auto e = std::make_unique<Engine>(48000, 0);
            auto cur = std::make_shared<Track>(e->next_track_id(), e->shared(), long_path,
                                               static_cast<int64_t>(long_wav.size()), kDecoderWav);
            auto nxt = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
            xc_track_info ci{}, ni{};
            bool ready = false;
            for (int i = 0; i < 15000; ++i) {
                cur->info(&ci);
                nxt->info(&ni);
                if ((ci.header_ready || ci.error != 0) && (ni.header_ready || ni.error != 0)) {
                    ready = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ready && ci.header_ready == 1 && ci.error == 0);
            CHECK(ni.header_ready == 1 && ni.error == 0);
            const int64_t target = 4 * 48000;
            CHECK(cur->orig.first_missing(target, target + 4800) == target);
            local_test::sticky_read_gate_arm(true);
            e->set_next(nxt);
            CHECK(local_test::sticky_read_gate_wait_entered(5000));
            const uint64_t next_gen_before = nxt->op_generation();
            local_test::decode_dispatch_gate_arm(true, kRoleCurrent);
            e->set_track(cur, 0);
            CHECK(local_test::decode_dispatch_gate_wait_entered(5000));
            CHECK(cur->orig.first_missing(0, 960) == 0);
            CHECK(cur->orig.first_missing(target, target + 4800) == target);
            CHECK(e->seek(target) == XC_OK);
            CHECK(nxt->op_generation() != next_gen_before);
            CHECK(local_test::sticky_read_gate_entered());  // next I/O still outstanding, not released/replaced
            local_test::decode_dispatch_gate_release();
            local_test::decode_dispatch_gate_arm(false, kRoleCurrent);
            bool fresh = false;
            for (int i = 0; i < 5000; ++i) {
                if (cur->orig.first_missing(target, target + 4800) == target + 4800) {
                    fresh = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(fresh);
            CHECK(local_test::sticky_read_gate_entered());  // proven without releasing/replacing next
            CHECK(cur->orig.first_missing(0, 960) == 0);    // stale dispatch snapshot published nothing
            cur->info(&ci);
            CHECK(ci.error == 0);
            const int64_t stale_before = local_test::stale_discards();
            local_test::sticky_read_gate_release();
            local_test::sticky_read_gate_arm(false);
            bool next_done = false;
            for (int i = 0; i < 3000; ++i) {
                if (!local_test::sticky_read_gate_entered()) {
                    next_done = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(next_done);
            bool stale_discarded = false;
            for (int i = 0; i < 3000; ++i) {
                if (local_test::stale_discards() > stale_before) {
                    stale_discarded = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(stale_discarded);
            xc_track_info nf{};
            for (int i = 0; i < 500; ++i) {
                nxt->info(&nf);
                if (nf.error != 0) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(nf.error == 0);
            e->stop();
            e->set_track(nullptr, 0);
            e->set_next(nullptr);
        }
        CHECK(local_test::active_readers() == 0);
        {
            // G6: deterministic eviction barrier. The next worker pauses at its eviction commit; a current
            // seek invalidates that snapshot, so the stale eviction must not remove a page wanted by the new
            // window (captured via an already-present PCM block at 16 s).
            const int long_rate = 8000;
            const int long_sec = 20;
            auto lpcm = gen_pcm(1, long_rate, long_rate * long_sec);
            Bytes lwav = build_wav(lpcm.data(), 1, long_rate, long_rate * long_sec, 16, 1);
            const std::wstring lpath = tmp.file(L"evict_next.wav");
            CHECK(write_bytes(lpath, lwav));
            auto e = std::make_unique<Engine>(48000, 0);
            auto cur = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
            auto nxt = std::make_shared<Track>(e->next_track_id(), e->shared(), lpath,
                                               static_cast<int64_t>(lwav.size()), kDecoderWav);
            xc_track_info ci{}, ni{};
            bool ready = false;
            for (int i = 0; i < 15000; ++i) {
                cur->info(&ci);
                nxt->info(&ni);
                if ((ci.header_ready || ci.error != 0) && (ni.header_ready || ni.error != 0)) {
                    ready = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ready && ci.header_ready == 1 && ci.error == 0);
            CHECK(ni.header_ready == 1 && ni.error == 0 && ni.duration_samples == 48000ll * long_sec);
            const int64_t marker_off = 16 * 48000;
            std::vector<int16_t> marker(960 * 2, 1234);
            CHECK(nxt->orig.write(marker_off, marker.data(), 960));
            CHECK(nxt->orig.first_missing(marker_off, marker_off + 960) == marker_off + 960);
            e->set_track(cur, 0);
            local_test::decode_evict_gate_arm(true, kRoleNext);
            e->set_next(nxt);
            CHECK(local_test::decode_evict_gate_wait_entered(5000));
            // Seek alone (next still attached) invalidates the paused next-slot snapshot.
            CHECK(e->seek(0) == XC_OK);
            CHECK(nxt->op_role() == kRoleNext);
            // Hold the worker at completion of this specific gated eviction so the next worker pass cannot
            // legitimately re-evict the marker before we observe the stale-eviction decision.
            local_test::decode_evict_done_arm(true);
            local_test::decode_evict_gate_release();
            local_test::decode_evict_gate_arm(false, kRoleNext);
            CHECK(local_test::decode_evict_done_wait_entered(3000));
            CHECK(nxt->op_role() == kRoleNext);
            CHECK(nxt->orig.first_missing(marker_off, marker_off + 960) == marker_off + 960);  // stale eviction skipped
            // Detach only after the specific stale eviction has completed; verify the completed pass too.
            const uint64_t next_passes_before = e->test_next_passes();
            e->set_next(nullptr);
            CHECK(nxt->op_role() == kRoleNone);
            local_test::decode_evict_done_release();
            local_test::decode_evict_done_arm(false);
            CHECK(e->test_wait_next_passes(next_passes_before + 1, 3000));
            CHECK(nxt->orig.first_missing(marker_off, marker_off + 960) == marker_off + 960);
            nxt->info(&ni);
            CHECK(ni.error == 0);
            local_test::decode_evict_done_release();
            local_test::decode_evict_done_arm(false);
            e->stop();
            e->set_track(nullptr, 0);
            e->set_next(nullptr);
        }
        CHECK(local_test::active_readers() == 0);
        // Shutdown during a genuinely kernel-pending overlapped read (borrowed overlapped pipe handle):
        // production wait/cancellation abandons without waiting for completion, and resources are retained
        // safely until the delayed completion is reaped.
        const int64_t big_frames = 48000ll * 20;
        auto bigpcm = gen_pcm(1, 48000, static_cast<int>(big_frames));
        Bytes bigwav = build_wav(bigpcm.data(), 1, 48000, static_cast<int>(big_frames), 16, 1);
        const std::wstring bp = tmp.file(L"big.wav");
        CHECK(write_bytes(bp, bigwav));
        local_test::reset_stats();
        {
            PendingPipe pipe;
            CHECK(pipe.ok);
            if (pipe.ok) {
                xc_engine* xe = xc_engine_create(48000, 0);
                CHECK(xe != nullptr);
                xc_track* bt = xe ? xc_track_create_cached(xe, bp.c_str(), static_cast<int64_t>(bigwav.size()),
                                                           kDecoderWav)
                                  : nullptr;
                CHECK(bt != nullptr);
                if (xe && bt) {
                    xc_track_info bi{};
                    CHECK(wait_ready(bt, &bi));
                    CHECK(bi.header_ready == 1 && bi.error == 0);
                    local_test::pending_io_pipe_arm(pipe.read_handle());
                    local_test::pending_io_gate_arm(true);
                    local_test::pending_io_reap_gate_arm(true);
                    CHECK(xc_engine_set_track(xe, bt, 0) == XC_OK);
                    CHECK(local_test::pending_io_gate_wait_entered(5000));  // genuinely pending in current worker
                    xc_track_release(bt);
                    const auto s0 = std::chrono::steady_clock::now();
                    xc_engine_destroy(xe);
                    const auto teardown_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                                   std::chrono::steady_clock::now() - s0)
                                                   .count();
                    CHECK(!local_test::pending_io_gate_entered());
                    CHECK(teardown_ms < 1500);
                    // Reaper is held before finalizing the cancelled op: teardown already returned and the
                    // outstanding reader/handle resources are safely retained until completion/reap.
                    CHECK(local_test::pending_io_reap_gate_wait_entered(3000));
                    CHECK(local_test::active_readers() >= 1);
                    local_test::pending_io_reap_gate_release();
                    bool drained = false;
                    for (int i = 0; i < 3000; ++i) {
                        if (local_test::active_readers() == 0) {
                            drained = true;
                            break;
                        }
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    CHECK(drained);
                } else if (xe) {
                    xc_engine_destroy(xe);
                }
                local_test::pending_io_pipe_arm(nullptr);
                local_test::pending_io_gate_arm(false);
                local_test::pending_io_reap_gate_arm(false);
                local_test::pending_io_reap_gate_release();
            }
        }
        CHECK(local_test::active_readers() == 0);
        CHECK(local_test::active_opus_decoders() == 0);
        // Same production pending cancellation path on the isolated next-slot worker, measuring teardown
        // separately from engine/track setup.
        {
            PendingPipe pipe;
            CHECK(pipe.ok);
            if (pipe.ok) {
                auto e = std::make_unique<Engine>(48000, 0);
                auto nt = std::make_shared<Track>(e->next_track_id(), e->shared(), bp,
                                                  static_cast<int64_t>(bigwav.size()), kDecoderWav);
                xc_track_info ti{};
                for (int i = 0; i < 15000; ++i) {
                    nt->info(&ti);
                    if (ti.header_ready || ti.error != 0) break;
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(ti.header_ready == 1 && ti.error == 0);
                local_test::pending_io_pipe_arm(pipe.read_handle());
                local_test::pending_io_gate_arm(true);
                e->set_next(nt);
                CHECK(local_test::pending_io_gate_wait_entered(5000));
                const auto s1 = std::chrono::steady_clock::now();
                e.reset();  // Engine destructor cancels the pending next-slot read and joins both decoder workers.
                const auto teardown_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                                 std::chrono::steady_clock::now() - s1)
                                                 .count();
                CHECK(!local_test::pending_io_gate_entered());
                CHECK(teardown_ms < 1500);
                nt.reset();  // Track/reader close defers CloseHandle until the pending op is reaped.
                bool drained = false;
                for (int i = 0; i < 3000; ++i) {
                    if (local_test::active_readers() == 0) {
                        drained = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(drained);
                local_test::pending_io_pipe_arm(nullptr);
                local_test::pending_io_gate_arm(false);
            }
        }
        CHECK(local_test::active_readers() == 0);
        local_test::reset_stats();

        // ---- W3-G fix6 H5: pre-issue allocation and reaper-startup failures are safe and leave the reader
        // usable; delayed kernel completion (event genuinely unsignalled) retains all resources across
        // teardown and releases them only after the pipe later completes, on both worker roles.
        {
            local_test::reset_stats();
            LocalReader r;
            CHECK(r.open_private(bp.c_str(), static_cast<int64_t>(bigwav.size())) == LocalStatus::Ok);
            CHECK(local_test::active_readers() == 1);
            uint8_t b[16] = {};
            for (int stage = 1; stage <= 4; ++stage) {
                local_test::fail_next_overlapped_io_stage(stage);
                CHECK(!r.read_at(0, b, sizeof(b)));
                CHECK(local_test::active_readers() == 1);
                CHECK(r.is_open());
            }
            local_test::fail_next_reaper_startup(true);
            CHECK(!r.read_at(0, b, sizeof(b)));
            CHECK(local_test::active_readers() == 1);
            CHECK(r.read_at(0, b, sizeof(b)));
            CHECK(std::memcmp(b, bigwav.data(), sizeof(b)) == 0);
            r.close();
            CHECK(local_test::active_readers() == 0);
            local_test::fail_next_overlapped_io_stage(0);
            local_test::fail_next_reaper_startup(false);
            local_test::pending_io_suppress_cancel_arm(false);
        }
        // Windows cancels pending I/O issued by a thread when that thread terminates; Engine destruction joins
        // both decoder workers, so genuine kernel-delayed retention is exercised while the engine (and issuing
        // worker) stay alive and the assigned track is detached, which cancels the read without CancelIoEx and
        // closes the reader only after the delayed kernel completion is reaped.
        for (int role_case = 0; role_case < 2; ++role_case) {
            const bool next_role = role_case == 1;
            PendingPipe pipe;
            CHECK(pipe.ok);
            if (!pipe.ok) continue;
            local_test::reset_stats();
            const int64_t destroyed_before = local_test::tracks_destroyed();
            if (!next_role) {
                xc_engine* xe = xc_engine_create(48000, 0);
                CHECK(xe != nullptr);
                xc_track* bt = xe ? xc_track_create_cached(xe, bp.c_str(), static_cast<int64_t>(bigwav.size()),
                                                           kDecoderWav)
                                  : nullptr;
                CHECK(bt != nullptr);
                if (xe && bt) {
                    xc_track_info bi{};
                    CHECK(wait_ready(bt, &bi));
                    CHECK(bi.header_ready == 1 && bi.error == 0);
                    CHECK(local_test::active_readers() == 1);
                    local_test::pending_io_pipe_arm(pipe.read_handle());
                    local_test::pending_io_gate_arm(true);
                    local_test::pending_io_suppress_cancel_arm(true);
                    CHECK(xc_engine_set_track(xe, bt, 0) == XC_OK);
                    CHECK(local_test::pending_io_gate_wait_entered(5000));
                    const auto s0 = std::chrono::steady_clock::now();
                    // Detach without destroying the engine: generation bump cancels the pending read.
                    CHECK(xc_engine_set_track(xe, nullptr, 0) == XC_OK);
                    bool gate_cleared = false;
                    for (int i = 0; i < 5000; ++i) {
                        if (!local_test::pending_io_gate_entered()) {
                            gate_cleared = true;
                            break;
                        }
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    const auto teardown_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                                   std::chrono::steady_clock::now() - s0)
                                                   .count();
                    CHECK(gate_cleared);
                    CHECK(teardown_ms < 1500);
                    xc_track_release(bt);
                    // Wait until engine retirement actually destroys the track (triggering its deferred reader
                    // close request) instead of inferring that from a fixed sleep.
                    bool destroyed = false;
                    for (int i = 0; i < 5000; ++i) {
                        if (local_test::tracks_destroyed() > destroyed_before) {
                            destroyed = true;
                            break;
                        }
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    CHECK(destroyed);
                    // Kernel completion is still outstanding (no CancelIoEx): the reader/handle stay retained.
                    CHECK(local_test::active_readers() == 1);
                    std::this_thread::sleep_for(std::chrono::milliseconds(20));
                    CHECK(local_test::active_readers() == 1);
                    CHECK(pipe.complete_pending());
                    bool drained = false;
                    for (int i = 0; i < 5000; ++i) {
                        if (local_test::active_readers() == 0) {
                            drained = true;
                            break;
                        }
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    CHECK(drained);
                }
                if (xe) xc_engine_destroy(xe);
            } else {
                auto e = std::make_unique<Engine>(48000, 0);
                auto nt = std::make_shared<Track>(e->next_track_id(), e->shared(), bp,
                                                  static_cast<int64_t>(bigwav.size()), kDecoderWav);
                xc_track_info ti{};
                bool ready = false;
                for (int i = 0; i < 15000; ++i) {
                    nt->info(&ti);
                    if (ti.header_ready || ti.error != 0) {
                        ready = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(ready && ti.header_ready == 1 && ti.error == 0);
                CHECK(local_test::active_readers() == 1);
                local_test::pending_io_pipe_arm(pipe.read_handle());
                local_test::pending_io_gate_arm(true);
                local_test::pending_io_suppress_cancel_arm(true);
                e->set_next(nt);
                CHECK(local_test::pending_io_gate_wait_entered(5000));
                const auto s1 = std::chrono::steady_clock::now();
                e->set_next(nullptr);  // generation bump cancels the pending next read while the worker stays alive
                bool gate_cleared = false;
                for (int i = 0; i < 5000; ++i) {
                    if (!local_test::pending_io_gate_entered()) {
                        gate_cleared = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                const auto teardown_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                                 std::chrono::steady_clock::now() - s1)
                                                 .count();
                CHECK(gate_cleared);
                CHECK(teardown_ms < 1500);
                nt.reset();  // deferred CloseHandle until the delayed completion is reaped
                // Wait for the engine-retired track destructor acknowledgement before asserting retention:
                // engine-held references can otherwise independently keep active_readers() at one.
                bool destroyed = false;
                for (int i = 0; i < 5000; ++i) {
                    if (local_test::tracks_destroyed() > destroyed_before) {
                        destroyed = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(destroyed);
                CHECK(local_test::active_readers() == 1);
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
                CHECK(local_test::active_readers() == 1);
                CHECK(pipe.complete_pending());
                bool drained = false;
                for (int i = 0; i < 5000; ++i) {
                    if (local_test::active_readers() == 0) {
                        drained = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(drained);
                e.reset();
            }
            local_test::pending_io_pipe_arm(nullptr);
            local_test::pending_io_gate_arm(false);
            local_test::pending_io_suppress_cancel_arm(false);
        }
        CHECK(local_test::active_readers() == 0);
        local_test::reset_stats();
    }

    // ---- G6/G16: engine shutdown during blocked preparation publishes a terminal state for surviving
    // handles and unwinds the reader; track destruction cancellation joins cleanly without publication ----
    {
        local_test::reset_stats();
        local_test::prepare_gate_arm(true);
        xc_engine* xe = xc_engine_create(48000, 0);
        CHECK(xe != nullptr);
        xc_track* t = xe ? xc_track_create_cached(xe, aPath.c_str(), aSize, kDecoderWav) : nullptr;
        CHECK(t != nullptr);
        if (xe && t) {
            CHECK(local_test::prepare_gate_wait_entered(5000));
            CHECK(local_test::active_readers() == 1);
            xc_engine_destroy(xe);
            xe = nullptr;
            // Engine cancellation exits the gate, unwinds the reader, then publishes XC_ERR_STATE.
            bool terminal = false;
            xc_track_info ti{};
            for (int i = 0; i < 5000; ++i) {
                CHECK(xc_track_info_get(t, &ti) == XC_OK);
                if (ti.error != 0 || ti.header_ready) {
                    terminal = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(terminal);
            CHECK(ti.header_ready == 0 && ti.error == XC_ERR_STATE);
            CHECK(!local_test::prepare_gate_entered());
            CHECK(local_test::active_readers() == 0);
            xc_track_release(t);
        } else if (xe) {
            xc_engine_destroy(xe);
        }
        CHECK(local_test::active_readers() == 0);
        // Track destruction while preparation is blocked: cancel_prepare wakes/joins the worker cleanly.
        local_test::prepare_gate_release();
        local_test::prepare_gate_arm(true);
        xc_engine* xe2 = xc_engine_create(48000, 0);
        CHECK(xe2 != nullptr);
        xc_track* t2 = xe2 ? xc_track_create_cached(xe2, aPath.c_str(), aSize, kDecoderWav) : nullptr;
        CHECK(t2 != nullptr);
        if (xe2 && t2) {
            CHECK(local_test::prepare_gate_wait_entered(5000));
            CHECK(local_test::active_readers() == 1);
            xc_track_release(t2);  // destructor sets cancel_prepare and joins the preparation worker
            CHECK(local_test::active_readers() == 0);
            CHECK(!local_test::prepare_gate_entered());
        }
        if (xe2) xc_engine_destroy(xe2);
        local_test::prepare_gate_release();
        local_test::prepare_gate_arm(false);
        local_test::reset_stats();
    }

    // ---- G16: mixed sparse (WebM) and local cache slots promote gaplessly in both orders ----
    {
        std::vector<uint8_t> wb = tone_webm();
        for (int order = 0; order < 2; ++order) {
            auto e = std::make_unique<Engine>(48000, 0);
            auto local = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
            auto sparse = std::make_shared<Track>(e->next_track_id(), e->shared(), static_cast<int64_t>(wb.size()), 0);
            CHECK(sparse->feed(0, wb.data(), wb.size()) == XC_OK);
            auto first = (order == 0) ? local : sparse;
            auto second = (order == 0) ? sparse : local;
            e->set_track(first, 0);
            e->set_next(second);
            xc_track_info ia{}, ib{};
            bool ok = false;
            // Establish full PCM coverage for both tracks before the accelerated render loop so promotion
            // never depends on decoder-worker scheduling.
            for (int i = 0; i < 20000; ++i) {
                local->info(&ia);
                sparse->info(&ib);
                const bool local_ok = ia.header_ready && ia.error == 0 &&
                                      local->orig.first_missing(0, aLen) == aLen;
                const int64_t sparse_len = ib.duration_samples;
                const bool sparse_ok = ib.header_ready && ib.error == 0 && sparse_len > 0 &&
                                       sparse->orig.first_missing(0, sparse_len) == sparse_len;
                ok = local_ok && sparse_ok;
                if (ok) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(ok);
            e->play(0);
            int changed = 0, ended = 0;
            int64_t changed_id = 0, ended_id = 0;
            std::vector<float> out(2 * 960);
            for (int block = 0; block < 20000 && ended == 0; ++block) {
                e->render(out.data(), 960);
                xc_event ev{};
                while (e->poll_event(&ev)) {
                    if (ev.type == XC_EV_TRACK_CHANGED) {
                        ++changed;
                        changed_id = ev.track_id;
                    } else if (ev.type == XC_EV_TRACK_ENDED) {
                        ++ended;
                        ended_id = ev.track_id;
                    }
                }
            }
            CHECK(changed == 1 && changed_id == second->id);
            CHECK(ended == 1 && ended_id == second->id);
            e->stop();
        }
        // Waveform-level active EQ run across mixed sparse/local slots (both orders and FIRs).
        for (int order = 0; order < 2; ++order) {
            for (int fir = 0; fir < 2; ++fir) {
                {
                    auto e = std::make_unique<Engine>(48000, 0);
                    auto local = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
                    auto sparse =
                        std::make_shared<Track>(e->next_track_id(), e->shared(), static_cast<int64_t>(wb.size()), 0);
                    CHECK(sparse->feed(0, wb.data(), wb.size()) == XC_OK);
                    int64_t localLen = 0, sparseLen = 0;
                    std::vector<int16_t> localRef, sparseRef;
                    decode_track_fully(*local, &localLen, &localRef);
                    decode_track_fully(*sparse, &sparseLen, &sparseRef);
                    CHECK(localLen == aLen);
                    CHECK(sparseLen > 48000 * 2);
                    const std::vector<float> taps = active_eq_taps(fir == 0);
                    const auto& first = order == 0 ? local : sparse;
                    const auto& second = order == 0 ? sparse : local;
                    const int64_t firstLen = order == 0 ? localLen : sparseLen;
                    const int64_t secondLen = order == 0 ? sparseLen : localLen;
                    const auto& r1 = order == 0 ? localRef : sparseRef;
                    const auto& r2 = order == 0 ? sparseRef : localRef;
                    run_active_eq_case(*e, first, second, firstLen, secondLen, r1, r2, taps,
                                       fir == 0 ? (order == 0 ? "mix-id-ls" : "mix-id-sl")
                                                : (order == 0 ? "mix-fir-ls" : "mix-fir-sl"));
                }
                CHECK(local_test::active_readers() == 0);
            }
        }
        CHECK(local_test::active_readers() == 0);
    }

    // ---- G16/G8: post-eviction seek on a resampled 44.1 kHz local track matches sequential PCM ----
    {
        auto sh = std::make_shared<Shared>();
        auto tr = std::make_shared<Track>(91, sh, bPath, bSize, kDecoderWav);
        xc_track_info ti{};
        for (int i = 0; i < 15000; ++i) {
            tr->info(&ti);
            if (ti.header_ready || ti.error != 0) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(ti.header_ready == 1 && ti.error == 0);
        for (int i = 0; i < 2000 && tr->orig.first_missing(0, bLen) < bLen; ++i) {
            (void)tr->decode_some(0, bLen, 50, nullptr);
        }
        CHECK(tr->orig.first_missing(0, bLen) == bLen);
        std::vector<int16_t> ref(static_cast<size_t>(bLen) * 2);
        {
            size_t off = 0;
            while (static_cast<int64_t>(off) < bLen) {
                const size_t n = static_cast<size_t>(std::min<int64_t>(960, bLen - static_cast<int64_t>(off)));
                CHECK(tr->orig_read(static_cast<int64_t>(off), ref.data() + off * 2, n) == n);
                off += n;
            }
        }
        tr->evict_range(0, 48000);
        CHECK(tr->orig.first_missing(bLen - 6000, bLen) < bLen);
        for (int i = 0; i < 1000 && tr->orig.first_missing(bLen - 6000, bLen) < bLen; ++i) {
            (void)tr->decode_some(bLen - 6000, bLen, 25, nullptr);
        }
        CHECK(tr->orig.first_missing(bLen - 6000, bLen) == bLen);
        std::vector<int16_t> got(5000 * 2);
        CHECK(tr->orig_read(bLen - 5000, got.data(), 5000) == 5000);
        CHECK(std::memcmp(got.data(), ref.data() + static_cast<size_t>(bLen - 5000) * 2,
                          5000 * 2 * sizeof(int16_t)) == 0);
        tr.reset();
        CHECK(local_test::active_readers() == 0);
    }

    // ---- 50 reopen/close cycles (cached entry, wait ready, release -> RAII reader closed synchronously) ----
    {
        xc_engine* xe = xc_engine_create(48000, 0);
        CHECK(xe != nullptr);
        if (xe) {
            for (int i = 0; i < 50; ++i) {
                xc_track* t = xc_track_create_cached(xe, aPath.c_str(), aSize, kDecoderWav);
                CHECK(t != nullptr);
                if (!t) break;
                xc_track_info ti{};
                CHECK(wait_ready(t, &ti));
                CHECK(ti.header_ready == 1 && ti.error == 0 && ti.duration_samples == aLen);
                xc_track_release(t);
                CHECK(local_test::active_readers() == 0);
            }
            xc_engine_destroy(xe);
        }
        CHECK(local_test::active_readers() == 0);
    }

    // ---- Vorbis mapping (one per active local slot) released on retire / unsupported tracking ----
    if (vorbis_compiled() && vorbis_self_test() && (xc_decoder_mask() & static_cast<uint32_t>(kDecoderOggVorbis))) {
        local_test::reset_stats();
        Bytes vb = build_ogg_vorbis(1, 48000, 9, 1024);
        const std::wstring vpath = tmp.file(L"map.ogg");
        CHECK(write_bytes(vpath, vb));
        {
            xc_engine* xe = xc_engine_create(48000, 0);
            CHECK(xe != nullptr);
            if (xe) {
                xc_track* t = xc_track_create_cached(xe, vpath.c_str(), static_cast<int64_t>(vb.size()),
                                                     kDecoderOggVorbis);
                CHECK(t != nullptr);
                if (t) {
                    xc_track_info ti{};
                    CHECK(wait_ready(t, &ti));
                    CHECK(ti.header_ready == 1 && ti.error == 0 && ti.duration_samples == 1024);
                    CHECK(local_test::active_mappings() == 1);
                    CHECK(local_test::mapping_bytes() == static_cast<int64_t>(vb.size()));
                    CHECK(local_test::active_vorbis_decoders() == 1);
                    xc_track_release(t);
                    CHECK(local_test::active_mappings() == 0);
                    CHECK(local_test::active_vorbis_decoders() == 0);
                    CHECK(local_test::mapping_bytes() == 0);
                    CHECK(local_test::active_readers() == 0);
                }
                xc_engine_destroy(xe);
            }
        }
        // G16: deletion while mapped in the current slot with forced post-deletion decoding of uncached PCM.
        // A long silent Vorbis stream (>10 s next-slot head) keeps the tail uncached; seek there only after
        // delete and prove a real backend read occurred through the still-valid mapping.
        {
            const int long_packets = 3900;
            const int64_t long_granule = static_cast<int64_t>(long_packets - 1) * 128;
            Bytes vlong = build_ogg_vorbis(1, 48000, long_packets, static_cast<int>(long_granule), 0x51u);
            CHECK(!vlong.empty());
            CHECK(write_bytes(vpath, vlong));
            local_test::reset_stats();
            {
                auto e = std::make_unique<Engine>(48000, 0);
                auto tr = std::make_shared<Track>(e->next_track_id(), e->shared(), vpath,
                                                  static_cast<int64_t>(vlong.size()), kDecoderOggVorbis);
                xc_track_info ti{};
                for (int i = 0; i < 15000; ++i) {
                    tr->info(&ti);
                    if (ti.header_ready || ti.error != 0) break;
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(ti.header_ready == 1 && ti.error == 0);
                CHECK(ti.duration_samples == long_granule);
                CHECK(local_test::active_mappings() == 1);
                // Nothing decoded into PCM yet (track not attached); tail is uncached before deletion.
                CHECK(tr->orig.first_missing(480000, 480200) == 480000);
                const int64_t reads_before_delete = local_test::vorbis_reads();
                CHECK(DeleteFileW(vpath.c_str()) != 0);
                e->set_track(tr, 480000);  // force decoding far tail after the file is deleted
                int16_t pcm[200 * 2] = {};
                bool got = false;
                for (int i = 0; i < 5000; ++i) {
                    if (tr->orig_read(480000, pcm, 200) == 200) {
                        got = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(got);
                CHECK(local_test::vorbis_reads() > reads_before_delete);  // post-deletion backend read via mapping
                CHECK(local_test::active_mappings() == 1);
                CHECK(pcm_is_silent(std::vector<int16_t>(pcm, pcm + 200 * 2), 0, 200));
                e->stop();
                e->set_track(nullptr, 0);
            }
            CHECK(local_test::active_mappings() == 0);
            CHECK(local_test::active_vorbis_decoders() == 0);
            CHECK(local_test::active_readers() == 0);
            CHECK(GetFileAttributesW(vpath.c_str()) == INVALID_FILE_ATTRIBUTES);
        }
        // G16: deletion while mapped in the next slot, then promotion and forced post-deletion decode of the
        // uncached tail (> 10 s next-slot head) through the next slot's surviving mapping.
        {
            const int long_packets = 3900;
            const int64_t long_granule = static_cast<int64_t>(long_packets - 1) * 128;
            Bytes vlong = build_ogg_vorbis(1, 48000, long_packets, static_cast<int>(long_granule), 0x52u);
            CHECK(!vlong.empty());
            CHECK(write_bytes(vpath, vlong));
            local_test::reset_stats();
            {
                auto e = std::make_unique<Engine>(48000, 0);
                auto cur = std::make_shared<Track>(e->next_track_id(), e->shared(), aPath, aSize, kDecoderWav);
                auto nxt = std::make_shared<Track>(e->next_track_id(), e->shared(), vpath,
                                                   static_cast<int64_t>(vlong.size()), kDecoderOggVorbis);
                xc_track_info ci{}, ni{};
                bool ready = false;
                for (int i = 0; i < 15000; ++i) {
                    cur->info(&ci);
                    nxt->info(&ni);
                    if ((ci.header_ready || ci.error != 0) && (ni.header_ready || ni.error != 0)) {
                        ready = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(ready && ci.header_ready == 1 && ci.error == 0);
                CHECK(ni.header_ready == 1 && ni.error == 0 && ni.duration_samples == long_granule);
                CHECK(local_test::active_mappings() == 1);
                e->set_track(cur, 0);
                e->set_next(nxt);
                // Confirm current WAV full readiness and the next head (10 s) before the accelerated render loop;
                // the >10 s tail stays uncached before deletion.
                bool cur_ready = false, head = false;
                for (int i = 0; i < 20000; ++i) {
                    cur_ready = cur->orig.first_missing(0, aLen) == aLen;
                    head = nxt->orig.first_missing(0, 480000) == 480000;
                    if (cur_ready && head) break;
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(cur_ready);
                CHECK(head);
                CHECK(nxt->orig.first_missing(480000, 480200) == 480000);
                const int64_t reads_before_delete = local_test::vorbis_reads();
                CHECK(DeleteFileW(vpath.c_str()) != 0);
                CHECK(e->play(0) == XC_OK);
                // Drive the short current WAV to its end so the next track is promoted; the promoted current
                // then decodes the uncached tail from the next slot's mapping after deletion.
                xc_event ev{};
                bool promoted = false;
                std::vector<float> out(960 * 2, 0.f);
                for (int b = 0; b < 2000 && !promoted; ++b) {
                    e->render(out.data(), 960);
                    while (e->poll_event(&ev)) {
                        if (ev.type == XC_EV_TRACK_CHANGED && ev.track_id == nxt->id) promoted = true;
                    }
                }
                CHECK(promoted);
                int16_t pcm[200 * 2] = {};
                bool got = false;
                for (int i = 0; i < 5000; ++i) {
                    if (nxt->orig_read(480000, pcm, 200) == 200) {
                        got = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(got);
                CHECK(local_test::vorbis_reads() > reads_before_delete);
                CHECK(local_test::active_mappings() == 1);
                CHECK(pcm_is_silent(std::vector<int16_t>(pcm, pcm + 200 * 2), 0, 200));
                e->stop();
                e->set_track(nullptr, 0);
                e->set_next(nullptr);
            }
            CHECK(local_test::active_mappings() == 0);
            CHECK(local_test::active_vorbis_decoders() == 0);
            CHECK(local_test::active_readers() == 0);
        }
        {
            // Ownership past engine destruction: a held track handle keeps its mapping/decoder alive after
            // the engine is gone; releasing the handle closes everything.
            CHECK(write_bytes(vpath, vb));
            local_test::reset_stats();
            xc_engine* xe = xc_engine_create(48000, 0);
            CHECK(xe != nullptr);
            xc_track* held = xe ? xc_track_create_cached(xe, vpath.c_str(), static_cast<int64_t>(vb.size()),
                                                         kDecoderOggVorbis)
                                : nullptr;
            CHECK(held != nullptr);
            if (xe && held) {
                xc_track_info ti{};
                CHECK(wait_ready(held, &ti));
                CHECK(ti.header_ready == 1 && ti.error == 0);
                CHECK(local_test::active_mappings() == 1 && local_test::active_vorbis_decoders() == 1);
                xc_engine_destroy(xe);
                xe = nullptr;
                CHECK(local_test::active_mappings() == 1 && local_test::active_vorbis_decoders() == 1);
                CHECK(xc_track_info_get(held, &ti) == XC_OK);
                CHECK(ti.header_ready == 1 && ti.error == 0 && ti.duration_samples == 1024);
                xc_track_release(held);
                CHECK(local_test::active_mappings() == 0 && local_test::active_vorbis_decoders() == 0 &&
                      local_test::active_readers() == 0);
            } else if (xe) {
                xc_engine_destroy(xe);
            }
        }
        // File can be deleted/renamed once the mapping/handle is released.
        CHECK(DeleteFileW(vpath.c_str()) != 0);
        local_test::reset_stats();
    } else {
        CHECK((xc_decoder_mask() & static_cast<uint32_t>(kDecoderOggVorbis)) == 0);
        xc_engine* xe = xc_engine_create(48000, 0);
        if (xe) {
            CHECK(xc_track_create_cached(xe, aPath.c_str(), aSize, kDecoderOggVorbis) == nullptr);
            xc_engine_destroy(xe);
        }
    }
    CHECK(local_test::active_opus_decoders() == 0);
#else
    report_skip_or_fail_suite("local handoff/delete gate (Windows only)");
#endif
}
