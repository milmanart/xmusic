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

namespace localtest {

inline int64_t abs_diff_rms(const std::vector<int16_t>& a, const std::vector<int16_t>& b, size_t offset_a,
                            size_t offset_b, size_t frames) {
    double sum = 0.0;
    size_t n = 0;
    for (size_t i = 0; i < frames; ++i) {
        for (int c = 0; c < 2; ++c) {
            const size_t ia = (offset_a + i) * 2 + c;
            const size_t ib = (offset_b + i) * 2 + c;
            if (ia >= a.size() || ib >= b.size()) break;
            const double d = static_cast<double>(a[ia]) - static_cast<double>(b[ib]);
            sum += d * d;
            ++n;
        }
    }
    return n ? static_cast<int64_t>(std::lround(std::sqrt(sum / static_cast<double>(n)))) : 0;
}
inline double rms(const std::vector<int16_t>& pcm) {
    if (pcm.empty()) return 0.0;
    double sum = 0.0;
    for (int16_t v : pcm) sum += static_cast<double>(v) * v;
    return std::sqrt(sum / static_cast<double>(pcm.size()));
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
    const uint32_t mask = xc_decoder_mask();
    CHECK((mask & static_cast<uint32_t>(kDecoderWav)) != 0);
    CHECK((mask & static_cast<uint32_t>(kDecoderFlac)) != 0);
    CHECK((mask & static_cast<uint32_t>(kDecoderMp3)) != 0);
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
        CHECK(dec.seek(m.frames48 / 2 + 3) == LocalStatus::Ok);
        size_t produced = 0;
        int16_t blockbuf[960 * 2];
        CHECK(dec.read(blockbuf, 960, &produced) == LocalStatus::Ok && produced == 960);
    }
    // MP3 bounded ID3v2 with footer flag (v2.4) skipped using synchsafe length + footer bytes.
    {
        Mp3Fixture m = build_mp3(1, 48000, 48000, true, false, false, 0, 0, 0);
        Bytes b = m.bytes;
        b[3] = 4;      // ID3v2.4
        b[5] = 0x10;   // footer present
        b.insert(b.begin() + 10 + 64, 10, 0);  // 10-byte footer inside the bounded ID3 extent
        const std::wstring path = tmp.file(L"id3footer.mp3");
        CHECK(write_bytes(path, b));
        LocalReader reader;
        CHECK(reader.open_private(path.c_str(), static_cast<int64_t>(b.size())) == LocalStatus::Ok);
        LocalDecoder dec;
        CHECK(dec.open(reader, kDecoderMp3) == LocalStatus::Ok);
        CHECK(dec.length_frames48() == m.frames48);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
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
                    CHECK(dec.seek(expect / 2 + 9) == LocalStatus::Ok);
                    int16_t buf[960 * 2];
                    size_t produced = 0;
                    CHECK(dec.read(buf, 960, &produced) == LocalStatus::Ok && produced == 960);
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
        LocalDecoder dec;
        CHECK(dec.open(r, kDecoderOggOpus) == LocalStatus::Ok);
        CHECK(dec.kind() == kDecoderOggOpus);
        CHECK(dec.rate() == 48000 && dec.channels() == 2);
        CHECK(dec.length_frames48() == fx.frames48);
        CHECK(local_validate_decoder(dec) == LocalStatus::Ok);
        CHECK(static_cast<int64_t>(decode_all(dec, fx.frames48, &reference)) == fx.frames48);
        CHECK(reference.size() == static_cast<size_t>(fx.frames48) * 2);
        CHECK(rms(reference) > 20.0);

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
                const int64_t rms_diff = abs_diff_rms(got, reference, 0, static_cast<size_t>(pos), n);
                const double ref_rms = rms(reference);
                if (rms_diff > static_cast<int64_t>(ref_rms * 0.5) + 250) {
                    std::printf("  opus seek drift pos=%lld rms_diff=%lld ref_rms=%.1f\n", (long long)pos,
                                (long long)rms_diff, ref_rms);
                }
                CHECK(rms_diff <= static_cast<int64_t>(ref_rms * 0.5) + 250);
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
    TempDir tmp;
    CHECK(tmp.ok);
    if (!tmp.ok) return;
    const uint32_t mask = xc_decoder_mask();
    const bool enabled = vorbis_compiled() && vorbis_self_test();
    if (!enabled) {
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
        const std::wstring path = tmp.file(L"silent48.ogg");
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
    }

    // ---- In-page/leaf failure: error is typed and the mapping/view is released promptly ----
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
            CHECK(st == LocalStatus::Error || st == LocalStatus::Io);
            CHECK(produced == 0);
            CHECK(local_test::active_mappings() == 0);
            CHECK(local_test::active_vorbis_decoders() == 0);
        }
        local_test::set_vorbis_fault_after(0);
        CHECK(local_test::active_mappings() == 0);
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
    TempDir tmp;
    CHECK(tmp.ok);
    if (!tmp.ok) return;

    const int aFrames = 48000 * 2 + 500;  // off-grid end at 48 kHz (partial final 960-frame block)
    auto aPcm = gen_pcm(2, 48000, aFrames);
    Bytes aWav = build_wav(aPcm.data(), 2, 48000, aFrames, 16, 1);
    const int bRaw = 44100 * 2 + 317;  // 44.1 kHz mono with fractional 48 kHz end
    auto bPcm = gen_pcm(1, 44100, bRaw);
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
            Engine e(48000, 0);
            const std::wstring& firstPath = order == 0 ? aPath : bPath;
            const std::wstring& secondPath = order == 0 ? bPath : aPath;
            const int64_t firstSize = order == 0 ? aSize : bSize;
            const int64_t secondSize = order == 0 ? bSize : aSize;
            const int64_t firstLen = order == 0 ? aLen : bLen;
            const int64_t secondLen = order == 0 ? bLen : aLen;
            auto first = std::make_shared<Track>(e.next_track_id(), e.shared(), firstPath, firstSize, kDecoderWav);
            auto second = std::make_shared<Track>(e.next_track_id(), e.shared(), secondPath, secondSize, kDecoderWav);
            e.set_track(first, 0);
            e.set_next(second);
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
            e.play(0);
            std::vector<float> out(2 * 960);
            int changed = 0, ended = 0;
            int64_t changed_id = 0, ended_id = 0;
            int audible_blocks = 0;
            bool paused = false;
            for (int block = 0; block < 12000 && ended == 0; ++block) {
                e.render(out.data(), 960);
                int nz = 0;
                for (float v : out) nz += std::fabs(v) > 1e-5f ? 1 : 0;
                if (nz > 100) ++audible_blocks;
                xc_event ev{};
                while (e.poll_event(&ev)) {
                    if (ev.type == XC_EV_TRACK_CHANGED) {
                        ++changed;
                        changed_id = ev.track_id;
                    } else if (ev.type == XC_EV_TRACK_ENDED) {
                        ++ended;
                        ended_id = ev.track_id;
                    }
                }
                if (changed == 1 && !paused) {
                    paused = true;
                    e.pause(0);
                    e.render(out.data(), 960);
                    e.play(0);
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(changed == 1);
            CHECK(ended == 1);
            CHECK(changed_id == second->id);
            CHECK(ended_id == second->id);
            CHECK(audible_blocks > 100);
            // Exact decoded interval (partial final block included) for both tracks.
            CHECK(first->orig.first_missing(0, firstLen) == firstLen);
            CHECK(second->orig.first_missing(0, secondLen) == secondLen);
            e.stop();
        }
        CHECK(local_test::active_readers() == 0);
        CHECK(local_test::active_opus_decoders() == 0);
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
            // Wrong expected length -> async typed error, zero header ready.
            xc_track* tw = xc_track_create_cached(xe, aPath.c_str(), aSize + 1, kDecoderWav);
            CHECK(tw != nullptr);
            if (tw) {
                xc_track_info ti{};
                CHECK(wait_ready(tw, &ti));
                CHECK(ti.header_ready == 0 && ti.error != 0);
                xc_track_release(tw);
            }
            // Wrong kind for a valid WAV signature -> async invalid, never retried.
            xc_track* tk = xc_track_create_cached(xe, aPath.c_str(), aSize, kDecoderFlac);
            CHECK(tk != nullptr);
            if (tk) {
                xc_track_info ti{};
                CHECK(wait_ready(tk, &ti));
                CHECK(ti.header_ready == 0 && ti.error != 0);
                xc_track_release(tk);
            }
            // Non-regular path (directory) rejected by worker with a typed error.
            xc_track* td = xc_track_create_cached(xe, tmp.path.c_str(), 100, kDecoderWav);
            if (td) {
                xc_track_info ti{};
                CHECK(wait_ready(td, &ti));
                CHECK(ti.header_ready == 0 && ti.error != 0);
                xc_track_release(td);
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
            CHECK(xc_engine_set_track(xe, nullptr, 0) == XC_OK);
            xc_engine_destroy(xe);
        }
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
