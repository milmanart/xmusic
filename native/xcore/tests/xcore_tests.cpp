// xcore unit tests. Built with the NDK as a plain executable and run on the emulator:
//   adb push xcore_tests /data/local/tmp && adb shell /data/local/tmp/xcore_tests
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <utility>
#include <vector>

#include "../src/bytestore.h"
#include "../src/eq_fir.h"
#include "../src/intervals.h"
#include "../src/pcmstore.h"
#include "../src/track.h"
#include "../src/engine.h"
#include <chrono>
#include <cmath>
#include <thread>
#include "../src/webm.h"
#include "../src/mp4_demux.h"
#include "../src/pcm_convert.h"
#include "../src/aac_mf_decoder.h"
#include "../src/media_probe.h"
#include "aac_fixtures.h"
#include "mp4_cases.h"
#include "opus.h"

static std::vector<uint8_t> tone_webm();
static std::vector<std::pair<int64_t, int64_t>> top_level_boxes(const std::vector<uint8_t>& b, const char* type);

static int failures = 0;
static int skipped_suites = 0;
#define CHECK(c)                                                         \
    do {                                                                 \
        if (!(c)) {                                                      \
            std::printf("FAIL %s:%d  %s\n", __FILE__, __LINE__, #c);     \
            ++failures;                                                  \
        }                                                                \
    } while (0)

#include "local_fixtures.h"
#include "local_cases.h"

static void test_intervals() {
    xc::IntervalSet s;
    s.add(10, 20);
    s.add(30, 40);
    s.add(20, 30);  // touching: merges into [10, 40)
    CHECK(s.ranges().size() == 1 && s.ranges()[0].first == 10 && s.ranges()[0].second == 40);
    CHECK(s.contains(10, 40) && !s.contains(9, 11) && !s.contains(39, 41));
    s.remove(15, 25);
    CHECK(s.ranges().size() == 2 && s.contains(10, 15) && s.contains(25, 40) && !s.contains(15, 16));
    auto g = s.first_gap(10, 50);
    CHECK(g.first == 15 && g.second == 25);
    g = s.first_gap(25, 40);
    CHECK(g.first == 40 && g.second == 40);
    g = s.first_gap(0, 5);
    CHECK(g.first == 0 && g.second == 5);
    CHECK(s.run_end(26) == 40 && s.run_end(15) == 15);
}

static void test_bytestore() {
    xc::ByteStore b(600 * 1024);
    std::vector<uint8_t> data(300 * 1024);
    for (size_t i = 0; i < data.size(); ++i) data[i] = static_cast<uint8_t>(i * 7);
    b.write(200 * 1024, data.data(), data.size());  // spans pages 0..1..
    std::vector<uint8_t> out(data.size());
    CHECK(b.read(200 * 1024, out.data(), out.size()) && out == data);
    CHECK(!b.read(199 * 1024, out.data(), 2048));
    auto g = b.first_gap(0, 600 * 1024);
    CHECK(g.first == 0 && g.second == 200 * 1024);
    g = b.first_gap(200 * 1024, 600 * 1024);
    CHECK(g.first == 500 * 1024 && g.second == 600 * 1024);
}

static void test_pcmstore() {
    xc::Retirer r;
    xc::PcmStore p;
    p.init(48000 * 4);  // capacity is larger than the track (as in the app: duration + 10 s)
    std::vector<int16_t> pcm(2 * 1500, 7);
    p.write(100, pcm.data(), 1500);  // [100, 1600): block 0 is incomplete, block 1 [960,1920) incomplete
    CHECK(p.ready_run(0, 960) == 0);
    std::vector<int16_t> more(2 * 960, 9);
    p.write(0, more.data(), 100);       // completes block 0
    CHECK(p.ready_run(0, 4000) == 960);  // block 1 still missing [1600, 1920)
    p.write(1600, more.data(), 320);
    CHECK(p.ready_run(0, 4000) == 1920);
    CHECK(p.first_missing(0, 48000) == 1920);
    std::vector<int16_t> out(2 * 1920);
    p.read(0, 1920, out.data());
    CHECK(out[0] == 9 && out[2 * 100] == 7 && out[2 * 1700] == 9);
    // end of track in the middle of a block
    const int64_t end = 48000 * 3 + 500;
    std::vector<int16_t> tail(2 * 1000, 1);
    p.write(end - 1000, tail.data(), 1000);
    CHECK(p.ready_run(end - 500, 500) == 0);  // last block not complete until the end is known
    p.set_end(end);
    CHECK(p.ready_run(end - 500, 500) == 500);
    p.evict_outside(48000, 1000000, &r, uint64_t(0));
    CHECK(p.ready_run(0, 10) == 0 && p.first_missing(0, 100) == 0);
    r.collect(~0ull, true);
}

static void test_pcmstore_immutable_blocks() {
    xc::PcmStore p;
    p.init(48000);
    std::vector<int16_t> first(2 * 960, 111);
    CHECK(p.write(0, first.data(), 960));
    CHECK(p.ready_run(0, 960) == 960);

    // Overlapping write covering already-published frames [0, 960) plus gap [960, 1440)
    // must keep [0, 960) bit-identical and fill only [960, 1440).
    std::vector<int16_t> second(2 * 1440, 222);
    CHECK(p.write(0, second.data(), 1440));
    std::vector<int16_t> tail(2 * 480, 222);
    CHECK(p.write(1440, tail.data(), 480));
    CHECK(p.ready_run(0, 1920) == 1920);
    std::vector<int16_t> out(2 * 1920);
    p.read(0, 1920, out.data());
    CHECK(out[0] == 111 && out[2 * 959] == 111);
    CHECK(out[2 * 960] == 222 && out[2 * 1919] == 222);
}

static void test_xf_track_lifetime() {
    auto file = tone_webm();
    xc::Engine e(48000, 0);
    auto a = std::make_shared<xc::Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(file.size()), 0);
    auto b = std::make_shared<xc::Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(file.size()), 0);
    a->feed(0, file.data(), file.size());
    b->feed(0, file.data(), file.size());
    std::weak_ptr<xc::Track> wa = a;
    e.set_track(a, 0);
    e.play(0);
    // Wait for the decoder worker after the track is held by the engine (the old wait before set_track always
    // timed out and only worked because opening a real audio device in play() happened to give the decoder time).
    for (int i = 0; i < 200 && a->orig.ready_run(0, 48000 * 3) < 48000 * 3; ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    CHECK(a->orig.ready_run(0, 48000 * 3) == 48000 * 3);
    std::vector<float> buf(2 * 960);
    for (int i = 0; i < 5; ++i) e.render(buf.data(), 960);
    a.reset();
    e.set_track(b, 0);  // starts 15 ms crossfade tail on `a`
    e.render(buf.data(), 240);  // render partial tail so xf_track stays active
    std::this_thread::sleep_for(std::chrono::milliseconds(20));
    CHECK(!wa.expired());  // still held as xf_track while fading out
    for (int i = 0; i < 4; ++i) e.render(buf.data(), 960);  // finish fade
    b.reset();
    e.set_track(nullptr, 0);
    e.render(buf.data(), 240);
    e.stop();
}

// Builds a minimal WebM in memory: EBML, Segment{Info, Tracks(A_OPUS), Cues, Cluster(Timecode, SimpleBlock x3)}.
static void put_id(std::vector<uint8_t>& v, uint32_t id) {
    if (id > 0xFFFFFF) v.push_back(id >> 24);
    if (id > 0xFFFF) v.push_back((id >> 16) & 0xFF);
    if (id > 0xFF) v.push_back((id >> 8) & 0xFF);
    v.push_back(id & 0xFF);
}
static void put_size8(std::vector<uint8_t>& v, uint64_t n) {
    v.push_back(0x01);
    for (int i = 6; i >= 0; --i) v.push_back((n >> (8 * i)) & 0xFF);
}
static std::vector<uint8_t> el(uint32_t id, const std::vector<uint8_t>& body) {
    std::vector<uint8_t> v;
    put_id(v, id);
    put_size8(v, body.size());
    v.insert(v.end(), body.begin(), body.end());
    return v;
}
static std::vector<uint8_t> uint_el(uint32_t id, uint64_t x, int n) {
    std::vector<uint8_t> b;
    for (int i = n - 1; i >= 0; --i) b.push_back((x >> (8 * i)) & 0xFF);
    return el(id, b);
}
static std::vector<uint8_t> cat(std::initializer_list<std::vector<uint8_t>> parts) {
    std::vector<uint8_t> v;
    for (auto& p : parts) v.insert(v.end(), p.begin(), p.end());
    return v;
}

static void test_webm() {
    using namespace xc::ebml;
    // Opus packets: encode 3 x 20 ms of silence.
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
    CHECK(enc && err == OPUS_OK);
    std::vector<std::vector<uint8_t>> pk;
    std::vector<int16_t> silence(960 * 2, 0);
    for (int i = 0; i < 3; ++i) {
        uint8_t buf[400];
        int n = opus_encode(enc, silence.data(), 960, buf, sizeof(buf));
        pk.emplace_back(buf, buf + n);
    }
    opus_encoder_destroy(enc);

    std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01, 0x80, 0xBB, 0, 0, 0, 0, 0};
    auto info = el(kInfo, cat({uint_el(kTimecodeScale, 1000000, 3), el(kDuration, {0x42, 0x70, 0, 0})}));  // 60.0 ms
    auto track = el(kTrackEntry, cat({uint_el(kTrackNumber, 1, 1), uint_el(kTrackType, 2, 1),
                                      el(kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(kCodecPrivate, head),
                                      uint_el(kCodecDelay, 6500000, 4)}));
    auto tracks = el(kTracks, track);
    auto block = [&](int16_t rel, const std::vector<uint8_t>& p) {
        std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
        b.insert(b.end(), p.begin(), p.end());
        return el(kSimpleBlock, b);
    };
    auto cluster = el(kCluster, cat({uint_el(kTimecode, 0, 1), block(0, pk[0]), block(20, pk[1]), block(40, pk[2])}));
    // Cues point at the cluster: position relative to segment data = len(info) + len(tracks) + len(cues).
    auto make_cues = [&](uint64_t pos) {
        return el(kCues, el(kCuePoint, cat({uint_el(kCueTime, 0, 1),
                                            el(kCueTrackPositions, cat({uint_el(0xF7, 1, 1), uint_el(kCueClusterPosition, pos, 4)}))})));
    };
    auto cues = make_cues(0);
    cues = make_cues(info.size() + tracks.size() + cues.size());
    auto segment = el(kSegment, cat({info, tracks, cues, cluster}));
    auto file = cat({el(kEBML, {}), segment});

    xc::ByteStore store(static_cast<int64_t>(file.size()));
    xc::WebmHeader h;
    int64_t nf = 0, nt = 0;
    std::string e;
    CHECK(xc::parse_header(store, &h, &nf, &nt, &e) == xc::ParseResult::NeedBytes && nf == 0);
    store.write(0, file.data(), file.size());
    CHECK(xc::parse_header(store, &h, &nf, &nt, &e) == xc::ParseResult::Done);
    CHECK(h.channels == 2 && h.pre_skip == 312 && h.have_cues && h.clusters.size() == 1);
    CHECK(h.duration_ms() == 60);
    CHECK(h.clusters[0].offset == h.first_cluster);
    xc::Cluster c = h.clusters[0];
    CHECK(xc::cluster_end_from_store(store, h, &c) && c.end == static_cast<int64_t>(file.size()));
    std::vector<uint8_t> cb(file.begin() + c.offset, file.end());
    CHECK(xc::parse_cluster(cb.data(), cb.size(), h, &c));
    CHECK(c.packets.size() == 3);
    if (c.packets.size() == 3) {
        CHECK(c.packets[0].start == -312 && c.packets[1].start == 960 - 312 && c.packets[2].start == 1920 - 312);
        CHECK(c.packets[0].frames == 960 && c.packets[1].size == pk[1].size());
    }
    // A cluster whose timecode is off the 20 ms frame grid must snap to it (lead, 30.11.2026): 1234 ms is
    // frame 62, sample 62*960 - 312 = 59208, and the next frame is one block later. The old formula gave 58920.
    auto late = el(kCluster, cat({uint_el(kTimecode, 1234, 2), block(0, pk[0]), block(20, pk[1])}));
    xc::Cluster c2;
    CHECK(xc::parse_cluster(late.data(), late.size(), h, &c2));
    CHECK(c2.packets.size() == 2);
    if (c2.packets.size() == 2) {
        CHECK(c2.packets[0].start == 62 * 960 - 312);
        CHECK(c2.packets[1].start == 63 * 960 - 312);
    }
    // floor, not round: T=0 stays at -pre_skip even for a legal 80 ms pre-skip, and a 10 ms frame is
    // placed on its own 480-sample grid (Neon, 30.11.2026).
    CHECK(xc::sample_start(0, 48.0L, 480) == -480);
    CHECK(xc::sample_start(20, 48.0L, 480) == 480);
    CHECK(xc::sample_start(10, 48.0L, 312, 480) == 168);
    // M9: playback lacing uses RFC 9559 flags (2=fixed, 3=EBML signed deltas), rejects malformed
    // current-track blocks/durations, and uses deterministic valid 3-byte Opus TOC packets (F8 00 00).
    auto parse_laced = [&](const std::vector<uint8_t>& body, xc::Cluster* out) -> bool {
        auto cl = el(kCluster, cat({uint_el(kTimecode, 0, 1), el(kSimpleBlock, body)}));
        *out = xc::Cluster{};
        return xc::parse_cluster(cl.data(), cl.size(), h, out);
    };
    {
        // flags 0x84 => lacing=2 (fixed); 3 frames of 3 valid Opus bytes each.
        xc::Cluster cf;
        CHECK(parse_laced({0x81, 0, 0, 0x84, 2, 0xF8, 0, 0, 0xF8, 0, 0, 0xF8, 0, 0}, &cf));
        CHECK(cf.packets.size() == 3);
        for (size_t i = 0; i < cf.packets.size(); ++i) {
            CHECK(cf.packets[i].size == 3 && cf.packets[i].frames == 960);
            CHECK(cf.packets[i].start == -312 + static_cast<int64_t>(i) * 960);
        }
        // Non-divisible fixed-size payload rejects the cluster.
        xc::Cluster cbad;
        CHECK(!parse_laced({0x81, 0, 0, 0x84, 2, 0xF8, 0, 0, 0xF8, 0}, &cbad));
        CHECK(cbad.packets.empty());
        // flags 0x86 => lacing=3 (EBML): first size 3, delta 0 (0xBF = bias 63).
        xc::Cluster ce;
        CHECK(parse_laced({0x81, 0, 0, 0x86, 2, 0x83, 0xBF, 0xF8, 0, 0, 0xF8, 0, 0, 0xF8, 0, 0}, &ce));
        CHECK(ce.packets.size() == 3);
        for (size_t i = 0; i < ce.packets.size(); ++i) {
            CHECK(ce.packets[i].size == 3 && ce.packets[i].frames == 960);
            CHECK(ce.packets[i].start == -312 + static_cast<int64_t>(i) * 960);
        }
        // Declared lacing count 1 is malformed in every mode.
        for (uint8_t flag : {uint8_t(0x82), uint8_t(0x84), uint8_t(0x86)}) {
            xc::Cluster c1;
            CHECK(!parse_laced({0x81, 0, 0, flag, 0, 0xF8, 0, 0}, &c1));
            CHECK(c1.packets.empty());
        }
        // M8: an out-of-timeline cluster Timecode rejects the cluster before any grid conversion.
        auto huge_tc = el(kCluster, cat({uint_el(kTimecode, 0xFFFFFFFFull, 4),
                                         el(kSimpleBlock, {0x81, 0, 0, 0x80, 0xF8, 0, 0})}));
        xc::Cluster c3;
        CHECK(!xc::parse_cluster(huge_tc.data(), huge_tc.size(), h, &c3));
        CHECK(c3.packets.empty());
    }
    if (!e.empty()) std::printf("webm error: %s\n", e.c_str());
}

// Track: a seek to any position inside a 20 ms block must leave that block fully ready (regression 30.11).
// 10 s stereo 440 Hz tone, Opus in WebM, two clusters with Cues.
static std::vector<uint8_t> tone_webm() {
    using namespace xc::ebml;
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
    std::vector<std::vector<uint8_t>> pk;
    std::vector<int16_t> pcm(960 * 2);
    for (int i = 0; i < 500; ++i) {  // 10 s of a 440 Hz tone
        for (int s = 0; s < 960; ++s) {
            const double tt = (i * 960 + s) / 48000.0;  // a chirp: every lag looks different
            int16_t v = static_cast<int16_t>(8000 * std::sin(2 * 3.14159265 * (200 * tt + 60 * tt * tt)));
            pcm[2 * s] = pcm[2 * s + 1] = v;
        }
        uint8_t buf[1500];
        int n = opus_encode(enc, pcm.data(), 960, buf, sizeof(buf));
        pk.emplace_back(buf, buf + n);
    }
    opus_encoder_destroy(enc);
    std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01, 0x80, 0xBB, 0, 0, 0, 0, 0};
    auto info = el(kInfo, cat({uint_el(kTimecodeScale, 1000000, 3), el(kDuration, {0x46, 0x1C, 0x40, 0})}));  // 10000.0
    auto tracks = el(kTracks, el(kTrackEntry, cat({uint_el(kTrackNumber, 1, 1), uint_el(kTrackType, 2, 1),
        el(kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(kCodecPrivate, head)})));
    auto cluster = [&](int first, int count) {
        std::vector<uint8_t> body = uint_el(kTimecode, static_cast<uint64_t>(first * 20), 2);
        for (int i = first; i < first + count; ++i) {
            int16_t rel = static_cast<int16_t>((i - first) * 20);
            std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
            b.insert(b.end(), pk[i].begin(), pk[i].end());
            auto e = el(kSimpleBlock, b);
            body.insert(body.end(), e.begin(), e.end());
        }
        return el(kCluster, body);
    };
    auto c1 = cluster(0, 250), c2 = cluster(250, 250);
    auto make_cues = [&](uint64_t p1, uint64_t p2) {
        auto cp = [&](uint64_t t, uint64_t p) {
            return el(kCuePoint, cat({uint_el(kCueTime, t, 2), el(kCueTrackPositions, cat({uint_el(0xF7, 1, 1), uint_el(kCueClusterPosition, p, 4)}))}));
        };
        return el(kCues, cat({cp(0, p1), cp(5000, p2)}));
    };
    auto cues = make_cues(0, 0);
    uint64_t base = info.size() + tracks.size() + cues.size();
    cues = make_cues(base, base + c1.size());
    auto file = cat({el(kEBML, {}), el(kSegment, cat({info, tracks, cues, c1, c2}))});
    return file;
}

// Long sparse WebM fixture (100 s duration) with two decoded regions (0..2 s and 80..82 s) and Cues for
// distant-seek/retention tests; packets are valid Opus frames reused across clusters.
static std::vector<uint8_t> sparse_long_webm() {
    using namespace xc::ebml;
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
    std::vector<std::vector<uint8_t>> pk;
    std::vector<int16_t> pcm(960 * 2);
    for (int i = 0; i < 100; ++i) {
        for (int s = 0; s < 960; ++s) {
            const double tt = (i * 960 + s) / 48000.0;
            const int16_t v = static_cast<int16_t>(6000 * std::sin(2 * 3.14159265 * (200 * tt + 40 * tt * tt)));
            pcm[2 * s] = pcm[2 * s + 1] = v;
        }
        uint8_t buf[1200];
        int n = opus_encode(enc, pcm.data(), 960, buf, sizeof(buf));
        if (n <= 0) n = 2;
        pk.emplace_back(buf, buf + n);
    }
    opus_encoder_destroy(enc);
    std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01, 0x80, 0xBB,
                                 0,   0,   0,   0,   0};
    const float dur_f = 100000.0f;  // 100000 ms
    uint32_t dur_bits = 0;
    std::memcpy(&dur_bits, &dur_f, sizeof(dur_bits));
    auto info = el(kInfo, cat({uint_el(kTimecodeScale, 1000000, 3),
                               el(kDuration, {static_cast<uint8_t>(dur_bits >> 24),
                                              static_cast<uint8_t>((dur_bits >> 16) & 0xFF),
                                              static_cast<uint8_t>((dur_bits >> 8) & 0xFF),
                                              static_cast<uint8_t>(dur_bits & 0xFF)})}));
    auto tracks = el(kTracks, el(kTrackEntry, cat({uint_el(kTrackNumber, 1, 1), uint_el(kTrackType, 2, 1),
        el(kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(kCodecPrivate, head)})));
    auto block = [&](int16_t rel, const std::vector<uint8_t>& p) {
        std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
        b.insert(b.end(), p.begin(), p.end());
        return el(kSimpleBlock, b);
    };
    auto cluster = [&](uint32_t tc_ms) {
        std::vector<uint8_t> body = uint_el(kTimecode, static_cast<uint64_t>(tc_ms), 4);
        for (int i = 0; i < 100; ++i) {
            auto e = block(static_cast<int16_t>(i * 20), pk[static_cast<size_t>(i)]);
            body.insert(body.end(), e.begin(), e.end());
        }
        return el(kCluster, body);
    };
    // Contiguous 0..82 s timeline (2 s clusters, 20 ms packets) with Cues at 0 and 80 s. A sparse fixture
    // with an unfilled 2..80 s hole is rejected by the production unfillable-gap contract; distant seek is
    // still exercised by evicting the target page and seeking 80 s while the stale next worker is paused.
    std::vector<std::vector<uint8_t>> clusters;
    for (uint32_t idx = 0; idx <= 40; ++idx) clusters.push_back(cluster(idx * 2000u));
    auto make_cues = [&](const std::vector<uint64_t>& positions) {
        std::vector<uint8_t> cue_body;
        for (size_t i = 0; i < positions.size(); ++i) {
            auto cp = el(kCuePoint, cat({uint_el(kCueTime, static_cast<uint64_t>(i) * 2000u, 4),
                el(kCueTrackPositions, cat({uint_el(0xF7, 1, 1), uint_el(kCueClusterPosition, positions[i], 4)}))}));
            cue_body.insert(cue_body.end(), cp.begin(), cp.end());
        }
        return el(kCues, cue_body);
    };
    std::vector<uint64_t> cue_positions(clusters.size(), 0);
    auto cues = make_cues(cue_positions);
    uint64_t base = info.size() + tracks.size() + cues.size();
    uint64_t cur_offset = base;
    for (size_t i = 0; i < clusters.size(); ++i) {
        cue_positions[i] = cur_offset;
        cur_offset += clusters[i].size();
    }
    cues = make_cues(cue_positions);
    std::vector<uint8_t> seg_body = cat({info, tracks, cues});
    for (const auto& cl : clusters) seg_body.insert(seg_body.end(), cl.begin(), cl.end());
    return cat({el(kEBML, {}), el(kSegment, seg_body)});
}

// Small 60 ms Opus/WebM probe fixture: optional video track and independently damaged first/last packets.
static std::vector<uint8_t> probe_webm(bool with_video, bool corrupt_first, bool corrupt_last,
                                       bool no_cues_trailing = false, bool split_clusters = false) {
    using namespace xc::ebml;
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
    std::vector<std::vector<uint8_t>> pk;
    std::vector<int16_t> pcm(960 * 2);
    for (int i = 0; i < 3; ++i) {
        for (int s = 0; s < 960; ++s) {
            const double tt = (i * 960 + s) / 48000.0;
            int16_t v = static_cast<int16_t>(6000 * std::sin(2 * 3.14159265 * 440.0 * tt));
            pcm[2 * s] = pcm[2 * s + 1] = v;
        }
        uint8_t buf[400];
        int n = opus_encode(enc, pcm.data(), 960, buf, sizeof(buf));
        pk.emplace_back(buf, buf + (n > 0 ? n : 1));
    }
    opus_encoder_destroy(enc);
    if (corrupt_first && !pk.empty()) std::fill(pk[0].begin(), pk[0].end(), 0xFF);
    if (corrupt_last && !pk.empty()) std::fill(pk[2].begin(), pk[2].end(), 0xFF);
    std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01, 0x80, 0xBB, 0, 0, 0, 0, 0};
    auto info = el(kInfo, cat({uint_el(kTimecodeScale, 1000000, 3), el(kDuration, {0x42, 0x70, 0, 0})}));  // 60.0 ms
    auto audio = el(kTrackEntry, cat({uint_el(kTrackNumber, 1, 1), uint_el(kTrackType, 2, 1),
                                      el(kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(kCodecPrivate, head),
                                      uint_el(kCodecDelay, 6500000, 4)}));
    std::vector<uint8_t> tracks_body = audio;
    if (with_video) {
        auto video = el(kTrackEntry, cat({uint_el(kTrackNumber, 2, 1), uint_el(kTrackType, 1, 1),
                                          el(kCodecID, {'V', '_', 'V', 'P', '8'})}));
        tracks_body = cat({audio, video});
    }
    auto tracks = el(kTracks, tracks_body);
    auto block = [&](int16_t rel, const std::vector<uint8_t>& p) {
        std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
        b.insert(b.end(), p.begin(), p.end());
        return el(kSimpleBlock, b);
    };
    if (no_cues_trailing) {
        // No Cues; trailing Void/Tags after the Cluster; optionally split the first presentation block across
        // two clusters (first cluster holds only <960 post-skip frames).
        auto c0 = split_clusters
            ? el(kCluster, cat({uint_el(kTimecode, 0, 1), block(0, pk[0])}))
            : el(kCluster, cat({uint_el(kTimecode, 0, 1), block(0, pk[0]), block(20, pk[1]), block(40, pk[2])}));
        std::vector<uint8_t> body = cat({info, tracks, c0});
        if (split_clusters) {
            auto c1 = el(kCluster, cat({uint_el(kTimecode, 20, 1), block(0, pk[1]), block(20, pk[2])}));
            body.insert(body.end(), c1.begin(), c1.end());
        }
        auto voidb = el(0xECu, std::vector<uint8_t>(8, 0));  // Void
        auto tagsb = el(0x1254C367u, {});                    // Tags
        body.insert(body.end(), voidb.begin(), voidb.end());
        body.insert(body.end(), tagsb.begin(), tagsb.end());
        auto segment = el(kSegment, body);
        return cat({el(kEBML, {}), segment});
    }
    auto cluster = el(kCluster, cat({uint_el(kTimecode, 0, 1), block(0, pk[0]), block(20, pk[1]), block(40, pk[2])}));
    auto make_cues = [&](uint64_t pos) {
        return el(kCues, el(kCuePoint, cat({uint_el(kCueTime, 0, 1),
                                            el(kCueTrackPositions, cat({uint_el(0xF7, 1, 1), uint_el(kCueClusterPosition, pos, 4)}))})));
    };
    auto cues = make_cues(0);
    cues = make_cues(info.size() + tracks.size() + cues.size());
    auto segment = el(kSegment, cat({info, tracks, cues, cluster}));
    return cat({el(kEBML, {}), segment});
}

// Additional WebM probe / stale-legacy endpoints (R19/R20):
// 0 delayed first packet, 1 header-valid damaged packet, 2 silent valid, 3 damaged A + healthy B,
// 4 sparse cues + damaged physical tail, 5 valid sub-960 presented clip.
static std::vector<uint8_t> probe_webm_extra(int kind) {
    using namespace xc::ebml;
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
    const int npk = kind == 3 ? 6 : (kind == 4 ? 3 : (kind == 5 ? 1 : 3));
    std::vector<std::vector<uint8_t>> pk;
    std::vector<int16_t> pcm(960 * 2);
    for (int i = 0; i < npk; ++i) {
        for (int s = 0; s < 960; ++s) {
            const double tt = (i * 960 + s) / 48000.0;
            int16_t v = kind == 2 ? 0 : static_cast<int16_t>(6000 * std::sin(2 * 3.14159265 * 440.0 * tt));
            pcm[2 * s] = pcm[2 * s + 1] = v;
        }
        uint8_t buf[400];
        int n = opus_encode(enc, pcm.data(), 960, buf, sizeof(buf));
        if (n <= 0) n = 1;
        pk.emplace_back(buf, buf + n);
    }
    opus_encoder_destroy(enc);
    if (kind == 1 && !pk[0].empty()) {
        // Keep the Opus TOC/frame header bytes valid; damage the payload (structural check cannot see it).
        for (size_t j = 3; j < pk[0].size(); ++j) pk[0][j] = static_cast<uint8_t>(pk[0][j] ^ 0x5A);
        if (pk[0].size() < 5) pk[0].push_back(0x5A);
    }
    if (kind == 3) std::fill(pk[0].begin(), pk[0].end(), 0xFF);
    if (kind == 4) std::fill(pk[2].begin(), pk[2].end(), 0xFF);
    std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01, 0x80, 0xBB, 0, 0, 0, 0, 0};
    std::vector<uint8_t> dur_bytes;
    if (kind == 4) dur_bytes = {0x42, 0xF0, 0, 0};       // 120.0 ms
    else if (kind == 5) dur_bytes = {0x41, 0xA0, 0, 0};  // 20.0 ms
    else dur_bytes = {0x42, 0x70, 0, 0};                 // 60.0 ms
    auto info = el(kInfo, cat({uint_el(kTimecodeScale, 1000000, 3), el(kDuration, dur_bytes)}));
    auto audio = el(kTrackEntry, cat({uint_el(kTrackNumber, 1, 1), uint_el(kTrackType, 2, 1),
                                      el(kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(kCodecPrivate, head)}));
    auto tracks = el(kTracks, audio);
    auto block = [&](int16_t rel, const std::vector<uint8_t>& p) {
        std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
        b.insert(b.end(), p.begin(), p.end());
        return el(kSimpleBlock, b);
    };
    auto make_cluster = [&](int tc_ms, const std::vector<std::pair<int, int>>& rel_pk) {
        std::vector<uint8_t> body = uint_el(kTimecode, static_cast<uint64_t>(tc_ms), 2);
        for (const auto& rp : rel_pk) {
            auto e = block(static_cast<int16_t>(rp.first), pk[static_cast<size_t>(rp.second)]);
            body.insert(body.end(), e.begin(), e.end());
        }
        return el(kCluster, body);
    };
    auto cues_for = [&](const std::vector<std::pair<uint64_t, uint64_t>>& pos) {
        std::vector<uint8_t> body;
        for (const auto& p : pos) {
            body = cat({body, el(kCuePoint, cat({uint_el(kCueTime, p.first, 2),
                el(kCueTrackPositions, cat({uint_el(0xF7, 1, 1), uint_el(kCueClusterPosition, p.second, 4)}))}))});
        }
        return el(kCues, body);
    };
    if (kind == 0) {
        auto c0 = make_cluster(0, {{100, 0}, {120, 1}, {140, 2}});
        auto c1 = cues_for({{0, 0}});
        uint64_t base = info.size() + tracks.size() + c1.size();
        c1 = cues_for({{0, base}});
        return cat({el(kEBML, {}), el(kSegment, cat({info, tracks, c1, c0}))});
    }
    if (kind == 3) {
        auto c0 = make_cluster(0, {{0, 0}, {20, 1}});
        auto c1 = make_cluster(40, {{0, 2}, {20, 3}, {40, 4}, {60, 5}});
        for (int attempt = 0; attempt < 2; ++attempt) {
            auto c = cues_for({{0, 0}, {40, 0}});
            uint64_t base = info.size() + tracks.size() + c.size();
            c = cues_for({{0, base}, {40, base + c0.size()}});
            if (attempt == 1) return cat({el(kEBML, {}), el(kSegment, cat({info, tracks, c, c0, c1}))});
        }
    }
    if (kind == 4) {
        auto c0 = make_cluster(0, {{0, 0}, {20, 1}});
        auto c1 = make_cluster(60, {{0, 2}});
        for (int attempt = 0; attempt < 2; ++attempt) {
            auto c = cues_for({{0, 0}});  // sparse cues: only the first cluster is listed
            uint64_t base = info.size() + tracks.size() + c.size();
            c = cues_for({{0, base}});
            if (attempt == 1) return cat({el(kEBML, {}), el(kSegment, cat({info, tracks, c, c0, c1}))});
        }
    }
    if (kind == 5) {
        auto c0 = make_cluster(0, {{0, 0}});
        return cat({el(kEBML, {}), el(kSegment, cat({info, tracks, c0}))});
    }
    if (kind == 6) {
        // L6: missing Info (default TimecodeScale), no Cues.
        auto c0 = make_cluster(0, {{0, 0}, {20, 1}, {40, 2}});
        return cat({el(kEBML, {}), el(kSegment, cat({tracks, c0}))});
    }
    auto c0 = make_cluster(0, {{0, 0}, {20, 1}, {40, 2}});
    auto c1 = cues_for({{0, 0}});
    uint64_t base = info.size() + tracks.size() + c1.size();
    c1 = cues_for({{0, base}});
    return cat({el(kEBML, {}), el(kSegment, cat({info, tracks, c1, c0}))});
}

static void test_track_seek() {
    auto file = tone_webm();

    auto sh = std::make_shared<xc::Shared>();
    xc::Track t(1, sh, static_cast<int64_t>(file.size()), 0);
    CHECK(t.feed(0, file.data(), file.size()) == XC_OK);
    CHECK(t.ready.load());
    t.set_role_and_bump(xc::kRoleCurrent);
    // Every residue of the block grid, in both clusters, after a sequential start elsewhere.
    for (int64_t need : {int64_t(48000 * 2 + 700), int64_t(48000 * 2 + 100), int64_t(48000 * 7 + 959), int64_t(48000 * 7 + 650), int64_t(312), int64_t(5000)}) {
        t.orig.clear(&sh->retirer, uint64_t(0));
        for (int i = 0; i < 40 && t.decode_some(need, need + 48000, 50); ++i) {
        }
        int64_t run = t.orig.ready_run(need, 48000);
        if (run < 48000 - 960) std::printf("  seek to %lld: ready run %lld\n", static_cast<long long>(need), static_cast<long long>(run));
        CHECK(run >= 48000 - 960);
    }
    // The very end of the track is a whole 20 ms block even when Duration is not block aligned; without this
    // the player stalls at the end instead of ending (Neon, 30.11.2026).
    t.orig.clear(&sh->retirer, uint64_t(0));
    for (int i = 0; i < 40 && t.decode_some(48000 * 10 - 960, 48000 * 10, 50); ++i) {
    }
    CHECK(t.orig.ready_run(48000 * 10 - 960, 960) == 960);
    xc_track_info ti;
    t.info(&ti);
    CHECK(ti.header_ready && ti.clusters == 2 && ti.channels == 2);
    sh->retirer.collect(~0ull, true);
}

// Mixer rules (В§4.3): no sound before 1.5 s are decoded; a seek inside decoded audio is a crossfade, never a click.
static void test_mixer_rules() {
    auto file = tone_webm();
    xc::Engine e(48000, 0);  // device never started: commands apply directly, render() is called by hand
    auto t = std::make_shared<xc::Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(file.size()), 0);
    e.set_track(t, 0);
    e.play(0);
    std::vector<float> buf(2 * 960);
    auto peak = [&] { float m = 0; for (float v : buf) m = std::max(m, std::fabs(v)); return m; };
    e.render(buf.data(), 960);
    CHECK(peak() == 0.f);  // nothing decoded yet: silence, not garbage
    xc_engine_status st;
    e.status(&st);
    CHECK(st.buffering == 1 && st.underruns == 0);
    t->feed(0, file.data(), file.size());
    for (int i = 0; i < 100 && t->orig.first_missing(0, 48000 * 3) < 48000 * 3; ++i) std::this_thread::sleep_for(std::chrono::milliseconds(10));
    // play ~0.5 s, collecting samples
    std::vector<float> all;
    for (int i = 0; i < 25; ++i) { e.render(buf.data(), 960); all.insert(all.end(), buf.begin(), buf.end()); }
    float mx = 0; for (float v : all) mx = std::max(mx, std::fabs(v));
    CHECK(mx > 0.1f);  // the tone plays
    e.status(&st);
    CHECK(st.buffering == 0 && st.state == XC_PLAYING);
    // seek back to 0.1 s (decoded): the output must stay continuous (crossfade), the largest step between
    // neighbouring samples stays near the tone's own slope (~0.015) instead of a click (~0.4).
    float last = all[all.size() - 2];
    e.seek(4800 + 311);
    float jump = 0;
    for (int i = 0; i < 5; ++i) {
        e.render(buf.data(), 960);
        for (size_t k = 0; k < buf.size(); k += 2) { jump = std::max(jump, std::fabs(buf[k] - last)); last = buf[k]; }
    }
    if (jump >= 0.06f) std::printf("  max step across the seek: %.3f\n", jump);
    CHECK(jump < 0.06f);
    e.status(&st);
    CHECK(st.cursor > 4800 && st.cursor < 4800 + 6000 && st.underruns == 0);
    // pause fades out, the cursor stops
    e.pause(30);
    for (int i = 0; i < 3; ++i) e.render(buf.data(), 960);  // 30 ms fade = 1440 frames
    CHECK(peak() == 0.f);
    e.status(&st);
    CHECK(st.state == XC_PAUSED);
}

// Debug tap: start/read returns the mixed output only once the requested capture is full, and stop/reset is safe.
static void test_tap_capture() {
    auto file = tone_webm();
    xc::Engine e(48000, 0);
    auto t = std::make_shared<xc::Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(file.size()), 0);
    e.set_track(t, 0);
    e.play(0);
    t->feed(0, file.data(), file.size());
    for (int i = 0; i < 100 && t->orig.first_missing(0, 48000 * 3) < 48000 * 3; ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    std::vector<float> buf(2 * 960);
    e.tap_start(32);
    CHECK(e.tap_read(buf.data(), 32) == 0);  // empty before any render
    e.render(buf.data(), 960);
    const int64_t got = e.tap_read(buf.data(), 32);
    CHECK(got == 32);
    bool nonZero = false;
    for (int i = 0; i < 32 * 6; ++i) nonZero = nonZero || buf[static_cast<size_t>(i)] != 0.f;
    CHECK(nonZero);
    e.tap_start(0);
    CHECK(e.tap_read(buf.data(), 8) == 0);
    e.tap_start((1LL << 26) + 1);  // out of range: capture stays off, no allocation
    CHECK(e.tap_read(buf.data(), 8) == 0);
}

// Capture restarts while a render thread is actively writing must be race-free and still complete.
static void test_tap_concurrent_restart() {
    auto file = tone_webm();
    xc::Engine e(48000, 0);
    auto t = std::make_shared<xc::Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(file.size()), 0);
    e.set_track(t, 0);
    e.play(0);
    t->feed(0, file.data(), file.size());
    for (int i = 0; i < 100 && t->orig.first_missing(0, 48000 * 3) < 48000 * 3; ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    std::atomic<bool> stop{false};
    std::thread renderer([&] {
        std::vector<float> out(2 * 960);
        while (!stop.load(std::memory_order_relaxed)) {
            e.render(out.data(), 960);
            std::this_thread::yield();
        }
    });
    for (int i = 0; i < 200; ++i) {
        e.tap_start(64);
        std::vector<float> tap(64 * 6);
        e.tap_read(tap.data(), 64);
    }
    e.tap_start(256);
    bool full = false;
    for (int i = 0; i < 1000 && !full; ++i) {
        std::vector<float> tap(256 * 6);
        if (e.tap_read(tap.data(), 256) == 256) full = true;
        else std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    CHECK(full);
    stop.store(true, std::memory_order_relaxed);
    renderer.join();
}

// A deliberate stop (pause/idle/close) must not be reported as a hardware device error, while an
// unexpected miniaudio stopped notification still surfaces as XC_EV_DEVICE_ERROR.
static void test_device_notification_suppresses_deliberate_stop() {
    xc::Engine e(48000, 0);
    ma_device_notification n;
    std::memset(&n, 0, sizeof(n));
    n.type = ma_device_notification_type_stopped;
    xc_event ev{};
    e.test_set_running(true);
    e.on_notification(&n);
    CHECK(e.poll_event(&ev) && ev.type == XC_EV_DEVICE_ERROR);
    e.test_set_stopping(true);
    e.on_notification(&n);
    CHECK(!e.poll_event(&ev));  // stopping_ suppresses the notification generated by ma_device_uninit
    e.test_set_stopping(false);
    e.test_set_running(false);
    e.on_notification(&n);
    CHECK(!e.poll_event(&ev));
}

// A connected host must buffer ahead before it can replace the local instrumental. If it stops
// delivering, locally prepared audio takes over while the last host frames are still available.
// Timeline notes (kVocalRampMs = 1000 ms): the vocal gain g and the host blend both ramp over 1 s,
// so the gain checks render a whole 48 000-frame second instead of the old 80 ms.
static void test_host_handoff() {
    constexpr int64_t sr = 48000;
    constexpr int ramp_blocks = 50;  // 50 * 960 = 48 000 frames = 1.0 s
    auto file = tone_webm();
    xc::Engine engine(sr, 0);
    auto track = std::make_shared<xc::Track>(engine.next_track_id(), engine.shared(), file.size(), 0);
    CHECK(track->feed(0, file.data(), file.size()) == XC_OK);
    engine.set_track(track, 0);
    engine.play(0);
    engine.set_vocal_off(true);
    for (int i = 0; i < 200 && track->orig.ready_run(0, sr * 9) < sr * 9; ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    CHECK(track->orig.ready_run(0, sr * 9) == sr * 9);
    xc_track_info ti;
    track->info(&ti);
    const int64_t track_end = ti.duration_samples;
    CHECK(track_end > sr * 9 && track_end < sr * 10);

    // 10 s buffers: the track ends just before 10 s (Opus pre-skip), and the test needs ~8.1 s of renders.
    std::vector<int16_t> local(sr * 10 * 2, 4096);
    std::vector<int16_t> host(sr * 10 * 2, -4096);
    auto local_epoch = track->inst_reset();
    CHECK(track->inst_write(local_epoch, 0, local.data(), sr * 10) == XC_OK);
    CHECK(track->inst_ready_until(0) == track_end);
    std::vector<float> out(960 * 2);
    // g ramps 0 -> 1 over 1 s; fade-in is 15 ms. After the full second the local instrumental is at full gain.
    for (int i = 0; i < ramp_blocks; ++i) engine.render(out.data(), 960);
    CHECK(std::fabs(out.back() - 0.125f) < 0.001f);

    auto host_epoch = track->inst_reset(true);
    CHECK(track->inst_ready_until(0) == track_end);
    CHECK(track->inst_write(host_epoch, 0, host.data(), sr, true) == XC_OK);
    engine.render(out.data(), 960);
    CHECK(!track->host_inst_selected.load());
    CHECK(std::fabs(out.back() - 0.125f) < 0.001f);

    // Next to a ready local instrumental the PC's is taken only at >= 6 s ahead (not 2 s):
    // 3 s + 3 s = 6 s of host audio is not enough once the playhead has advanced past 1 s.
    CHECK(track->inst_write(host_epoch, sr, host.data() + sr * 2, sr * 3, true) == XC_OK);
    engine.render(out.data(), 960);
    CHECK(!track->host_inst_selected.load());
    // Extend the host buffer to 8 s, leaving > 6 s ahead of the ~1.04 s playhead: the host is selected now.
    CHECK(track->inst_write(host_epoch, sr * 4, host.data() + sr * 8, sr * 4, true) == XC_OK);
    // host_mix also ramps 0 -> 1 over 1 s (kVocalRampMs), so render a full second of blend to reach -0.125.
    for (int i = 0; i < ramp_blocks; ++i) engine.render(out.data(), 960);
    CHECK(track->host_inst_selected.load());
    CHECK(std::fabs(out.back() + 0.125f) < 0.001f);

    // Link stops delivering. The restarted local worker can reset and fill its own buffer
    // without cutting the already-playing PC audio.
    local_epoch = track->inst_reset();
    CHECK(track->inst_ready_until(0, true) == sr * 8);
    CHECK(track->inst_write(local_epoch, sr, local.data() + sr * 2, sr * 9) == XC_OK);
    CHECK(track->inst_ready_until(sr) == track_end);
    engine.render(out.data(), 960);
    CHECK(track->host_inst_selected.load());
    CHECK(std::fabs(out.back() + 0.125f) < 0.001f);
    // Playhead is ~2.06 s; render ~6.06 s to pass the 8 s end of host audio while still inside the local
    // instrumental (10 s track). The host is deselected once < 300 ms of its audio remain and the local
    // instrumental takes over at full gain.
    for (int i = 0; i < 304; ++i) engine.render(out.data(), 960);
    CHECK(!track->host_inst_selected.load());
    CHECK(std::fabs(out.back() - 0.125f) < 0.001f);
    xc_engine_status status;
    engine.status(&status);
    CHECK(status.underruns == 0);
    CHECK(std::fabs(out.back()) <= 0.2f);

    track->inst_reset(true);
    CHECK(track->inst_write(host_epoch, 0, host.data(), sr, true) == XC_ERR_STATE);
    CHECK(track->inst_ready_until(sr) == track_end);
}

// Decoding from byte 0 and from the middle of a cluster must land on the same timeline: lag 0 (lead, 30.11.2026).
static void test_mid_cluster_lag() {
    auto file = tone_webm();
    auto sh = std::make_shared<xc::Shared>();
    xc::Track t(1, sh, static_cast<int64_t>(file.size()), 0);
    t.feed(0, file.data(), file.size());
    t.set_role_and_bump(xc::kRoleCurrent);
    const int64_t A = 48000 * 6 + 123, N = 48000 / 2;  // inside the second cluster (it starts at 5 s)
    for (int i = 0; i < 200 && t.decode_some(0, A + N + 960, 50); ++i) {
    }
    std::vector<int16_t> seq(N * 2), mid(N * 2);
    CHECK(t.orig.ready_run(A, N) == N);
    t.orig.read(A, N, seq.data());
    t.orig.clear(&sh->retirer, uint64_t(0));
    for (int i = 0; i < 40 && t.decode_some(A, A + N + 960, 50); ++i) {
    }
    CHECK(t.orig.ready_run(A, N) == N);
    t.orig.read(A, N, mid.data());
    // best lag in В±300 samples by squared error
    int best_lag = 999;
    double best = 1e300;
    for (int lag = -300; lag <= 300; ++lag) {
        double e = 0;
        for (int64_t k = 400; k < N - 400; ++k) {
            double d = double(seq[2 * k]) - double(mid[2 * (k + lag)]);
            e += d * d;
        }
        if (e < best) { best = e; best_lag = lag; }
    }
    int maxdiff = 0, early = 0;
    for (int64_t k = 0; k < N * 2; ++k) {
        int d = std::abs(int(seq[k]) - int(mid[k]));
        if (k < 2 * 4800) early = std::max(early, d); else maxdiff = std::max(maxdiff, d);
    }
    std::printf("  mid-cluster decode: lag %d, max diff first 100 ms %d, after %d (of 32768)\n", best_lag, early, maxdiff);
    CHECK(best_lag == 0);
    CHECK(maxdiff <= 328);  // < 1 % of full scale after the 80 ms pre-roll
    sh->retirer.collect(~0ull, true);
}

// Evicted bytes (streams > 48 MB) are fetched again; the decoder waits instead of writing silence.
static void test_evicted_bytes_refetch() {
    auto file = tone_webm();
    auto sh = std::make_shared<xc::Shared>();
    xc::Track t(1, sh, static_cast<int64_t>(file.size()), 0);
    t.feed(0, file.data(), file.size());
    t.set_role_and_bump(xc::kRoleCurrent);
    for (int i = 0; i < 200 && t.decode_some(0, 48000 * 10, 50); ++i) {
    }
    // forget the bytes of the 7..8 s region and its decoded audio
    int64_t off = 0, cs = 0, ce = 0;
    CHECK(t.cluster_at(48000 * 7, &off, &cs, &ce) == XC_OK);
    const int64_t a = off + (ce - off) / 2, b = ce;  // second half of the second cluster
    t.forget_bytes_for_test(a, b);
    t.orig.clear(&sh->retirer, uint64_t(0));
    t.set_role_position_and_bump(t.op_role(), 48000 * 7);
    for (int i = 0; i < 40 && t.decode_some(48000 * 7, 48000 * 10, 50); ++i) {
    }
    const int64_t ready = t.orig.ready_run(48000 * 7, 48000 * 3);
    CHECK(ready < 48000 * 3);  // stopped at the hole, no silence written over it
    int64_t from = 0, to = 0;
    CHECK(t.next_fetch(1 << 20, &from, &to) && from <= a && to >= b - 1);
    t.feed(a, file.data() + a, static_cast<size_t>(b - a));
    for (int i = 0; i < 80 && t.decode_some(48000 * 7, 48000 * 10, 50); ++i) {
    }
    CHECK(t.orig.ready_run(48000 * 7, 48000 * 3 - 960) >= 48000 * 3 - 960);
    std::vector<int16_t> pcm(2 * 4800);
    t.orig.read(48000 * 9, 4800, pcm.data());
    int peak = 0;
    for (int16_t v : pcm) peak = std::max(peak, std::abs(int(v)));
    CHECK(peak > 2000);  // real audio, not silence
    sh->retirer.collect(~0ull, true);
}

// Focus host (B1): a headless track вЂ” no engine, no audio callback вЂ” fed with the same WebM in shuffled chunks
// decodes bit-exact the same PCM as an engine track for a mid-file range, stops at the first sample whose bytes
// are missing, and frees decoded pages on evict.
static void test_host_track() {
    auto file = tone_webm();
    const int64_t L = static_cast<int64_t>(file.size());
    const int64_t A = 48000 * 6 + 123, N = 48000 / 2;  // 0.5 s inside the second cluster (it starts at 5 s)

    // Reference: an engine track (same Shared/Track code the player uses), fed in one piece.
    auto sh = std::make_shared<xc::Shared>();
    xc::Track ref(1, sh, L, 0);
    CHECK(ref.feed(0, file.data(), file.size()) == XC_OK);
    ref.set_role_and_bump(xc::kRoleCurrent);
    for (int i = 0; i < 200 && ref.decode_some(A, A + N + 960, 64); ++i) {
    }
    CHECK(ref.orig.ready_run(A, N) == N);
    std::vector<int16_t> ref_pcm(N * 2);
    CHECK(ref.orig.read_if_ready(A, N, ref_pcm.data()));

    // The host track: the C API, chunks arriving back to front (any offset, any order).
    xc_track* ht = xc_host_track_create(L, 0);
    CHECK(ht != nullptr);
    if (!ht) return;
    CHECK(xc_track_id(ht) > 0);
    const int64_t kChunk = 16 * 1024;
    std::vector<std::pair<int64_t, int64_t>> chunks;
    for (int64_t off = 0; off < L; off += kChunk) chunks.emplace_back(off, std::min(L, off + kChunk));
    for (auto it = chunks.rbegin(); it != chunks.rend(); ++it) {
        CHECK(xc_track_feed(ht, it->first, file.data() + it->first,
                            static_cast<size_t>(it->second - it->first)) == XC_OK);
    }
    xc_track_info hi;
    CHECK(xc_track_info_get(ht, &hi) == XC_OK);
    CHECK(hi.header_ready == 1 && hi.channels == 2 && hi.clusters == 2);

    int64_t m = xc_host_track_decode(ht, A, A + 3 * 48000 + 960);  // wide enough to span several 1 s PCM pages
    CHECK(m == A + 3 * 48000 + 960);  // the whole range is decoded: first missing == to
    std::vector<int16_t> host_pcm(N * 2);
    CHECK(xc_track_orig_read(ht, A, host_pcm.data(), N) == static_cast<size_t>(N));
    CHECK(host_pcm == ref_pcm);  // bit-exact versus the engine track

    // Missing second cluster: the decode stops at the first sample that cluster carries.
    int64_t c2_off = 0, c2_start = 0, c2_end = 0;
    CHECK(xc_track_cluster_at(ht, 48000 * 5, &c2_off, &c2_start, &c2_end) == XC_OK);
    CHECK(c2_off > 0 && c2_start == 48000 * 5 - 312);
    xc_track* hole = xc_host_track_create(L, 0);
    CHECK(hole != nullptr);
    if (hole) {
        CHECK(xc_track_feed(hole, 0, file.data(), static_cast<size_t>(c2_off)) == XC_OK);
        const int64_t from = 48000 * 4, to = 48000 * 6;
        const int64_t miss = xc_host_track_decode(hole, from, to);
        std::printf("  host track without cluster 2: stops at %lld (expected %lld)\n",
                    static_cast<long long>(miss), static_cast<long long>(c2_start));
        CHECK(miss == c2_start);
        CHECK(miss > from && miss < to);
        std::vector<int16_t> before(static_cast<size_t>((miss - from) * 2));
        CHECK(xc_track_orig_read(hole, from, before.data(), static_cast<size_t>(miss - from))
              == static_cast<size_t>(miss - from));  // everything before the hole is there
        int16_t one[2] = {0, 0};
        CHECK(xc_track_orig_read(hole, miss, one, 1) == 0);  // the hole itself is not decoded
        xc_track_info hi2;
        CHECK(xc_track_info_get(hole, &hi2) == XC_OK && hi2.duration_samples > 0);
        xc_track_release(hole);
    }

    // Evict frees everything outside the kept window at once (no audio callback holds those pages).
    CHECK(xc_track_info_get(ht, &hi) == XC_OK);
    const int64_t before = hi.pcm_bytes;
    CHECK(before > 0);
    std::vector<int16_t> probe(960 * 2);
    CHECK(xc_track_orig_read(ht, A + 48000, probe.data(), 960) == 960);  // decoded, one page past the window
    xc_host_track_evict(ht, A, A + N);
    CHECK(xc_track_info_get(ht, &hi) == XC_OK);
    std::printf("  host track decoded PCM: %lld -> %lld bytes after evict\n",
                static_cast<long long>(before), static_cast<long long>(hi.pcm_bytes));
    CHECK(hi.pcm_bytes > 0 && hi.pcm_bytes < before);
    CHECK(hi.pcm_bytes <= 2 * 48000 * 2 * 2);  // at most the two 1 s pages around the window
    CHECK(xc_track_orig_read(ht, A + 48000, probe.data(), 960) == 0);  // that page was freed
    CHECK(xc_track_orig_read(ht, A, probe.data(), 960) == 960);        // the kept window survived
    xc_track_release(ht);
    CHECK(xc_host_track_decode(nullptr, 0, 1) == XC_ERR_ARG);
    xc_host_track_evict(nullptr, 0, 1);  // no crash
    sh->retirer.collect(~0ull, true);
}

// ---- P8 FIR EQ + R2 silent watchdog ---------------------------------------------------------------------------

static const double kPi = 3.14159265358979323846;
static const int kEqBandHz[10] = {31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000};

// Port of EqFirDesigner's forward radix-2 FFT (double precision, size = taps) used only to build test taps.
static void test_fft_forward_double(std::vector<double>& re, std::vector<double>& im) {
    const int n = static_cast<int>(re.size());
    const int half = n >> 1;
    std::vector<double> cos_t(static_cast<size_t>(half)), sin_t(static_cast<size_t>(half));
    const double step = -2.0 * kPi / n;
    for (int k = 0; k < half; ++k) {
        cos_t[static_cast<size_t>(k)] = std::cos(step * k);
        sin_t[static_cast<size_t>(k)] = std::sin(step * k);
    }
    int j = 0;
    for (int i = 1; i < n; ++i) {
        int bit = n >> 1;
        while (j & bit) {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
        if (i < j) {
            std::swap(re[static_cast<size_t>(i)], re[static_cast<size_t>(j)]);
            std::swap(im[static_cast<size_t>(i)], im[static_cast<size_t>(j)]);
        }
    }
    for (int len = 2; len <= n; len <<= 1) {
        const int half_len = len >> 1;
        const int tw_step = n / len;
        for (int start = 0; start < n; start += len) {
            int k = 0;
            for (int m = 0; m < half_len; ++m, k += tw_step) {
                const double wr = cos_t[static_cast<size_t>(k)];
                const double wi = sin_t[static_cast<size_t>(k)];
                const int i0 = start + m, i1 = i0 + half_len;
                const double tr = re[static_cast<size_t>(i1)] * wr - im[static_cast<size_t>(i1)] * wi;
                const double ti = re[static_cast<size_t>(i1)] * wi + im[static_cast<size_t>(i1)] * wr;
                re[static_cast<size_t>(i1)] = re[static_cast<size_t>(i0)] - tr;
                im[static_cast<size_t>(i1)] = im[static_cast<size_t>(i0)] - ti;
                re[static_cast<size_t>(i0)] += tr;
                im[static_cast<size_t>(i0)] += ti;
            }
        }
    }
}

static double eq_interp_db(double logf, const std::vector<double>& gains) {
    double log_bands[10];
    for (int i = 0; i < 10; ++i) log_bands[i] = std::log10(static_cast<double>(kEqBandHz[i]));
    if (logf <= log_bands[0]) return gains[0];
    if (logf >= log_bands[9]) return gains[9];
    for (int i = 0; i < 9; ++i) {
        if (logf <= log_bands[i + 1]) {
            const double slope = (gains[static_cast<size_t>(i + 1)] - gains[static_cast<size_t>(i)]) /
                                 (log_bands[i + 1] - log_bands[i]);
            return slope * (logf - log_bands[i]) + gains[static_cast<size_t>(i)];
        }
    }
    return gains[9];
}

static double eq_preamp_db(const std::vector<double>& gains) {
    double mx = 0.0;
    for (double g : gains) {
        if (g > mx) mx = g;
    }
    return mx == 0.0 ? 0.0 : -mx;
}

static double eq_ideal_response_db(const std::vector<double>& gains, double frequency_hz) {
    const double f = frequency_hz > 1.0 ? frequency_hz : 1.0;
    return eq_interp_db(std::log10(f), gains) + eq_preamp_db(gains);
}

// Port of EqFirDesigner.design: log-interpolated real even magnitude spectrum -> IFFT -> roll by taps/2 ->
// symmetric Hann window.
static std::vector<float> eq_design_fir(const std::vector<double>& gains, int sample_rate, int taps) {
    const int half = taps / 2;
    std::vector<double> re(static_cast<size_t>(taps), 0.0), im(static_cast<size_t>(taps), 0.0);
    const double preamp = eq_preamp_db(gains);
    for (int k = 0; k <= half; ++k) {
        const double frequency = static_cast<double>(k) * sample_rate / taps;
        const double logf = std::log10(frequency > 1.0 ? frequency : 1.0);
        const double db = eq_interp_db(logf, gains) + preamp;
        const double magnitude = std::pow(10.0, db / 20.0);
        re[static_cast<size_t>(k)] = magnitude;
        if (k >= 1 && k < half) re[static_cast<size_t>(taps - k)] = magnitude;
    }
    test_fft_forward_double(re, im);
    std::vector<float> out(static_cast<size_t>(taps), 0.f);
    const double window_den = static_cast<double>(taps - 1);
    for (int i = 0; i < taps; ++i) {
        const int source = (i + half) & (taps - 1);
        const double window = 0.5 - 0.5 * std::cos(2.0 * kPi * i / window_den);
        out[static_cast<size_t>(i)] = static_cast<float>(re[static_cast<size_t>(source)] / taps * window);
    }
    return out;
}

static void fill_sine_block(std::vector<float>& interleaved, int64_t start_frame, double freq, double amp,
                            int sample_rate) {
    const double w = 2.0 * kPi * freq / sample_rate;
    const int frames = static_cast<int>(interleaved.size() / 2);
    for (int n = 0; n < frames; ++n) {
        const float v = static_cast<float>(amp * std::sin(w * static_cast<double>(start_frame + n)));
        interleaved[static_cast<size_t>(2 * n)] = v;
        interleaved[static_cast<size_t>(2 * n + 1)] = v;
    }
}

// Measures the steady-state amplitude response in dB of a FIR to a stereo sine at `freq`.
static double measure_fir_gain_db(xc::EqFir& fir, double freq, int sample_rate) {
    const int block = static_cast<int>(xc::EqFir::kBlock);
    std::vector<float> in(static_cast<size_t>(2 * block)), out(static_cast<size_t>(2 * block));
    double sum_out = 0.0, sum_in = 0.0;
    for (int b = 0; b < 12; ++b) {
        fill_sine_block(in, static_cast<int64_t>(b) * block, freq, 0.5, sample_rate);
        fir.process_block(in.data(), out.data());
        if (b >= 4) {
            for (int n = 0; n < block; ++n) {
                const double o = out[static_cast<size_t>(2 * n)];
                const double i = in[static_cast<size_t>(2 * n)];
                sum_out += o * o;
                sum_in += i * i;
            }
        }
    }
    return 10.0 * std::log10(sum_out / sum_in);
}

static void test_eq_fir_flat_and_gain_accuracy() {
    const int sr = 48000;
    const std::vector<double> bass = {6.0, 5.0, 3.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
    const std::vector<float> taps = eq_design_fir(bass, sr, xc::EqFir::kMaxTaps);
    CHECK(taps.size() == 4096);

    for (double freq : {62.0, 1000.0, 8000.0}) {
        xc::EqFir fir;
        CHECK(!fir.active());
        CHECK(fir.group_delay_frames() == 0);
        CHECK(fir.set_ir(taps.data(), 4096, sr));
        CHECK(fir.active());
        CHECK(fir.group_delay_frames() == (4096 - 1) / 2);
        const double gain_db = measure_fir_gain_db(fir, freq, sr);
        const double ideal_db = eq_ideal_response_db(bass, freq);
        if (std::fabs(gain_db - ideal_db) > 0.5) {
            std::printf("  eq_fir %g Hz: %.3f dB, ideal %.3f dB\n", freq, gain_db, ideal_db);
        }
        CHECK(std::fabs(gain_db - ideal_db) <= 0.5);
    }

    // Disabling crossfades out over 50 ms and then reports inactive; the bypass path is bit-exact.
    xc::EqFir fir;
    CHECK(fir.set_ir(taps.data(), 4096, sr));
    std::vector<float> in(static_cast<size_t>(2 * xc::EqFir::kBlock)), out(in.size());
    fill_sine_block(in, 0, 1000.0, 0.5, sr);
    fir.process_block(in.data(), out.data());
    CHECK(fir.set_ir(nullptr, 0, sr));
    CHECK(fir.set_ir(taps.data(), 0, sr));  // count == 0 disables as well
    CHECK(fir.active());                     // still fading out to bypass
    // 2400 frame ramp at 48 kHz: two 2048-frame blocks finish it.
    for (int b = 0; b < 2; ++b) {
        fill_sine_block(in, static_cast<int64_t>(b + 1) * xc::EqFir::kBlock, 1000.0, 0.5, sr);
        fir.process_block(in.data(), out.data());
    }
    CHECK(!fir.active());
    CHECK(fir.group_delay_frames() == 0);
    fill_sine_block(in, 3 * xc::EqFir::kBlock, 1000.0, 0.5, sr);
    fir.process_block(in.data(), out.data());
    CHECK(std::memcmp(in.data(), out.data(), in.size() * sizeof(float)) == 0);
}

static void test_eq_fir_crossfade_no_click() {
    const int sr = 48000;
    const std::vector<double> bass = {6.0, 5.0, 3.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
    const std::vector<double> clarity = {0.0, 0.0, 0.0, -1.0, -1.0, 0.0, 1.5, 3.0, 4.0, 4.5};
    const std::vector<float> h_bass = eq_design_fir(bass, sr, 4096);
    const std::vector<float> h_clarity = eq_design_fir(clarity, sr, 4096);
    xc::EqFir fir;
    CHECK(fir.set_ir(h_bass.data(), 4096, sr));
    const double freq = 440.0;
    std::vector<float> in(static_cast<size_t>(2 * xc::EqFir::kBlock)), out(in.size());
    int64_t frame = 0;
    auto run_block = [&](double* max_jump, double* last_l, double* last_r, bool* have_last) {
        fill_sine_block(in, frame, freq, 0.5, sr);
        frame += xc::EqFir::kBlock;
        fir.process_block(in.data(), out.data());
        for (int n = 0; n < xc::EqFir::kBlock; ++n) {
            const double l = out[static_cast<size_t>(2 * n)];
            const double r = out[static_cast<size_t>(2 * n + 1)];
            if (*have_last) {
                const double jump = std::max(std::fabs(l - *last_l), std::fabs(r - *last_r));
                if (jump > *max_jump) *max_jump = jump;
            }
            *last_l = l;
            *last_r = r;
            *have_last = true;
        }
    };
    double max_jump = 0.0, last_l = 0.0, last_r = 0.0;
    bool have_last = false;
    for (int b = 0; b < 6; ++b) run_block(&max_jump, &last_l, &last_r, &have_last);  // settle
    max_jump = 0.0;
    CHECK(fir.set_ir(h_clarity.data(), 4096, sr));
    for (int b = 0; b < 6; ++b) run_block(&max_jump, &last_l, &last_r, &have_last);
    if (max_jump >= 0.15) std::printf("  eq_fir crossfade max sample jump: %.4f\n", max_jump);
    CHECK(max_jump < 0.15);
}

static void test_eq_fir_rejects_invalid_taps() {
    const int sr = 48000;
    const std::vector<double> bass = {6.0, 5.0, 3.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
    const std::vector<float> taps = eq_design_fir(bass, sr, 4096);
    xc::EqFir fir;
    CHECK(fir.set_ir(taps.data(), 4096, sr));
    CHECK(fir.active());

    std::vector<float> not_pow2(3000, 0.0f);
    std::vector<float> nan_taps = taps;
    nan_taps[17] = std::numeric_limits<float>::quiet_NaN();
    std::vector<float> inf_taps = taps;
    inf_taps[0] = std::numeric_limits<float>::infinity();
    std::vector<float> ninf_taps = taps;
    ninf_taps[4095] = -std::numeric_limits<float>::infinity();
    std::vector<float> too_small(32, 0.0f);
    std::vector<float> too_big(8192, 0.0f);

    CHECK(!fir.set_ir(not_pow2.data(), 3000, sr));
    CHECK(!fir.set_ir(nan_taps.data(), 4096, sr));
    CHECK(!fir.set_ir(inf_taps.data(), 4096, sr));
    CHECK(!fir.set_ir(ninf_taps.data(), 4096, sr));
    CHECK(!fir.set_ir(too_small.data(), 32, sr));
    CHECK(!fir.set_ir(too_big.data(), 8192, sr));
    CHECK(!fir.set_ir(nullptr, 4096, sr));
    CHECK(!fir.set_ir(taps.data(), -1, sr));
    // The previous filter is untouched and still has the bass response.
    CHECK(fir.active());
    CHECK(fir.group_delay_frames() == (4096 - 1) / 2);
    const double gain_db = measure_fir_gain_db(fir, 1000.0, sr);
    CHECK(std::fabs(gain_db - eq_ideal_response_db(bass, 1000.0)) <= 0.5);

    // C ABI validation: invalid taps return XC_ERR_ARG and leave the installed filter intact.
    xc_engine* e = xc_engine_create(sr, 0);
    CHECK(e != nullptr);
    if (e) {
        CHECK(xc_engine_set_eq_ir(e, taps.data(), 4096) == XC_OK);
        CHECK(xc_engine_set_eq_ir(e, not_pow2.data(), 3000) == XC_ERR_ARG);
        CHECK(xc_engine_set_eq_ir(e, nan_taps.data(), 4096) == XC_ERR_ARG);
        CHECK(xc_engine_set_eq_ir(e, inf_taps.data(), 4096) == XC_ERR_ARG);
        CHECK(xc_engine_set_eq_ir(e, nullptr, 4096) == XC_ERR_ARG);
        CHECK(xc_engine_set_eq_ir(e, nullptr, 0) == XC_OK);
        CHECK(xc_engine_set_eq_ir(e, nullptr, 4096) == XC_ERR_ARG);
        xc_engine_destroy(e);
    }
    CHECK(xc_engine_list_output_devices(nullptr, nullptr, 0) == XC_ERR_ARG);
    CHECK(xc_engine_set_output_device(nullptr, nullptr) == XC_ERR_ARG);
}

static void test_silent_watchdog_reopens_and_caps() {
    xc::Engine e(48000, 0);
    e.test_set_auto_housekeeping(false);
    e.test_set_fake_device(true);
    e.test_set_pub_playing(false);  // playing, not silent
    e.test_run_housekeeping_at(10000);  // baseline: frozen generation
    CHECK(e.test_start_calls() == 0);

    e.test_run_housekeeping_at(12999);  // 2999 ms frozen: below the 3 s threshold
    CHECK(e.test_start_calls() == 0);

    e.test_run_housekeeping_at(13001);  // attempt 1
    CHECK(e.test_start_calls() == 1);

    e.test_run_housekeeping_at(13999);  // 1000 ms backoff not elapsed
    CHECK(e.test_start_calls() == 1);
    e.test_run_housekeeping_at(14001);  // attempt 2 (backoff 1000)
    CHECK(e.test_start_calls() == 2);

    e.test_run_housekeeping_at(15999);  // 2000 ms backoff not elapsed
    CHECK(e.test_start_calls() == 2);
    e.test_run_housekeeping_at(16001);  // attempt 3 (backoff 2000)
    CHECK(e.test_start_calls() == 3);

    xc_event ev{};
    CHECK(!e.poll_event(&ev));
    e.test_run_housekeeping_at(20000);  // 4000 ms backoff not elapsed yet
    CHECK(e.test_start_calls() == 3);
    CHECK(!e.poll_event(&ev));

    e.test_run_housekeeping_at(20001);  // cap reached: no fourth attempt, pause + DEVICE_ERROR
    CHECK(e.test_start_calls() == 3);
    CHECK(e.poll_event(&ev) && ev.type == XC_EV_DEVICE_ERROR && ev.arg == XC_ERR_DEVICE);
    xc_engine_status st;
    e.status(&st);
    CHECK(st.state == XC_PAUSED);

    // Callback progress resets the reopen budget.
    xc::Engine p(48000, 0);
    p.test_set_auto_housekeeping(false);
    p.test_set_fake_device(true);
    p.test_set_pub_playing(false);
    p.test_run_housekeeping_at(5000);
    p.test_run_housekeeping_at(8001);
    CHECK(p.test_start_calls() == 1);
    p.test_bump_gen();                  // render() advanced sh_->gen
    p.test_run_housekeeping_at(9000);   // progress observed -> counters reset
    p.test_run_housekeeping_at(12001);  // a fresh attempt is allowed
    CHECK(p.test_start_calls() == 2);
}

// ---- W1-A review fixes: B1/B2/H1/H2/H3/H4/M1 ---------------------------------------------------------------

static std::shared_ptr<xc::Track> make_pcm_track(xc::Engine& e, const std::vector<int16_t>& pcm, int64_t frames) {
    auto t = std::make_shared<xc::Track>(e.next_track_id(), e.shared(), 1, 0);
    t->orig.init(frames + 48000);
    CHECK(t->orig.write(0, pcm.data(), frames));
    t->orig.set_end(frames);
    t->end_samples.store(frames, std::memory_order_release);
    t->ready.store(true, std::memory_order_release);
    return t;
}

static void fill_tone_pcm(std::vector<int16_t>& pcm, int64_t frames, double freq, double amp, int sr,
                          int64_t from = 0, int64_t to = -1) {
    if (to < 0 || to > frames) to = frames;
    for (int64_t n = from; n < to; ++n) {
        const double tt = static_cast<double>(n) / sr;
        const int16_t v = static_cast<int16_t>(amp * std::sin(2.0 * kPi * freq * tt));
        pcm[2 * n] = v;
        pcm[2 * n + 1] = v;
    }
}

static void test_wasapi_latency_formula_and_cache() {
    // W1-A В§3.2: successful GetStreamLatency adds one internal period; fallback uses period * periods; 0..2000.
    CHECK(xc::wasapi_base_latency_ms(true, 100000, 480, 48000, 2) == 20);  // 10 ms stream + 10 ms period
    CHECK(xc::wasapi_base_latency_ms(true, 250000, 144, 48000, 3) == 28);  // 25 ms + 3 ms
    CHECK(xc::wasapi_base_latency_ms(false, 250000, 480, 48000, 3) == 30);
    CHECK(xc::wasapi_base_latency_ms(true, 0, 480, 48000, 2) == 20);
    CHECK(xc::wasapi_base_latency_ms(true, 5000000000LL, 480, 48000, 2) == 2000);
    CHECK(xc::wasapi_base_latency_ms(false, 0, 0, 48000, 0) == 0);

    xc::Engine e(48000, 0);
    e.test_set_auto_housekeeping(false);
    e.test_set_fake_device(true);
    e.test_set_fake_latency_base_ms(12);
    e.test_set_eq_latency_ms(7);
    CHECK(e.output_latency_ms() == 19);
    e.test_set_eq_latency_ms(1995);
    CHECK(e.output_latency_ms() == 2000);  // clamped
    e.test_set_eq_latency_ms(7);
    CHECK(e.stop() == XC_OK);
    CHECK(e.output_latency_ms() == -1);  // invalidated on stop
    CHECK(e.play(0) == XC_OK);           // fake open re-measures base latency
    CHECK(e.output_latency_ms() == 19);

    // Reroute notification only invalidates/requests a serialized reopen; housekeeping restarts and re-measures.
    ma_device_notification n;
    std::memset(&n, 0, sizeof(n));
    n.type = ma_device_notification_type_rerouted;
    e.on_notification(&n);
    CHECK(e.output_latency_ms() == -1);
    const int before = e.test_start_attempts();
    e.test_run_housekeeping_at(5000);
    CHECK(e.test_start_attempts() == before + 1);
    CHECK(e.test_is_running());
    CHECK(e.output_latency_ms() == 19);

    // Poll concurrently while the device repeatedly stops, reopens and receives reroute notifications.
    xc::Engine s(48000, 0);
    s.test_set_auto_housekeeping(false);
    s.test_set_fake_device(true);
    s.test_set_fake_latency_base_ms(5);
    s.test_set_eq_latency_ms(3);
    std::atomic<bool> done{false};
    std::atomic<bool> bad{false};
    std::thread poll([&] {
        while (!done.load(std::memory_order_relaxed)) {
            const int32_t lat = s.output_latency_ms();
            xc_engine_status st{};
            s.status(&st);
            if (lat != -1 && lat != 8) bad.store(true);
            if (st.output_latency_ms != -1 && st.output_latency_ms != 8) bad.store(true);
        }
    });
    std::vector<float> buf(2 * 480);
    for (int i = 0; i < 120 && !bad.load(); ++i) {
        if (i % 5 == 0) s.on_notification(&n);
        if (i % 3 == 0) s.stop();
        s.play(0);
        s.render(buf.data(), 480);
        s.test_run_housekeeping_at(100000 + i * 10);
    }
    done.store(true, std::memory_order_relaxed);
    poll.join();
    CHECK(!bad.load());
}

static void test_silent_watchdog_blocked_callback_cap_and_retry() {
    // Scenario A: a blocked callback resumes exactly during the cap quiesce. stop_locked waits for it (like
    // ma_device_uninit), the cap path rechecks sh_->gen/progress and keeps playback instead of pausing.
    {
        xc::Engine e(48000, 0);
        e.test_set_auto_housekeeping(false);
        e.test_set_fake_device(true);
        std::vector<int16_t> pcm(2 * 96000, 0);
        fill_tone_pcm(pcm, 96000, 440.0, 8000.0, 48000);
        auto t = make_pcm_track(e, pcm, 96000);
        e.set_track(t, 0);
        e.play(0);
        std::vector<float> buf(2 * 480);
        e.render(buf.data(), 480);
        xc_engine_status st{};
        e.status(&st);
        CHECK(st.state == XC_PLAYING);
        e.test_run_housekeeping_at(10000);
        e.test_run_housekeeping_at(13001);
        e.test_run_housekeeping_at(14001);
        e.test_run_housekeeping_at(16001);
        CHECK(e.test_start_calls() == 3);

        e.test_set_render_gate(true);
        std::thread renderer([&] {
            std::vector<float> rb(2 * 480);
            e.render(rb.data(), 480);
        });
        CHECK(e.test_wait_render_entered(2000));
        std::thread cap([&] { e.test_run_housekeeping_at(20001); });
        bool waiting = false;
        for (int i = 0; i < 2000 && !waiting; ++i) {
            waiting = e.test_fake_stop_waiting() > 0;
            if (!waiting) std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(waiting);
        // Cap path must not have published anything while the callback is still in flight.
        xc_event ev{};
        CHECK(!e.poll_event(&ev));
        e.status(&st);
        CHECK(st.state == XC_PLAYING);
        CHECK(e.test_start_calls() == 3);

        e.test_release_render_gate();
        renderer.join();
        cap.join();
        e.test_set_render_gate(false);
        CHECK(e.test_start_calls() == 4);  // progress observed -> restarted fresh device
        CHECK(e.test_is_running());
        CHECK(!e.poll_event(&ev));
        e.status(&st);
        CHECK(st.state == XC_PLAYING);
    }

    // Scenario B: truly frozen callback at the cap: device is quiesced/closed, PAUSED published and exactly one
    // DEVICE_ERROR emitted; an explicit play() retry reopens and restores a fresh watchdog budget.
    {
        xc::Engine e(48000, 0);
        e.test_set_auto_housekeeping(false);
        e.test_set_fake_device(true);
        std::vector<int16_t> pcm(2 * 96000, 0);
        fill_tone_pcm(pcm, 96000, 440.0, 8000.0, 48000);
        auto t = make_pcm_track(e, pcm, 96000);
        e.set_track(t, 0);
        e.play(0);
        std::vector<float> buf(2 * 480);
        e.render(buf.data(), 480);
        e.test_run_housekeeping_at(10000);
        e.test_run_housekeeping_at(13001);
        e.test_run_housekeeping_at(14001);
        e.test_run_housekeeping_at(16001);
        CHECK(e.test_start_calls() == 3);
        e.test_run_housekeeping_at(20001);  // cap
        CHECK(e.test_start_calls() == 3);
        CHECK(!e.test_is_running());
        xc_engine_status st{};
        e.status(&st);
        CHECK(st.state == XC_PAUSED);
        xc_event ev{};
        CHECK(e.poll_event(&ev) && ev.type == XC_EV_DEVICE_ERROR && ev.arg == XC_ERR_DEVICE);
        CHECK(!e.poll_event(&ev));

        CHECK(e.play(0) == XC_OK);  // explicit retry path
        CHECK(e.test_start_calls() == 4);
        CHECK(e.test_is_running());
        e.render(buf.data(), 480);
        e.status(&st);
        CHECK(st.state == XC_PLAYING);
        e.test_run_housekeeping_at(30000);  // fresh baseline
        e.test_run_housekeeping_at(33001);  // budget reset: a new attempt is allowed
        CHECK(e.test_start_calls() == 5);
    }
}

static void test_eq_generation_seek_no_stale() {
    const int sr = 48000;
    const int64_t frames = 192000;  // 4 s
    std::vector<int16_t> pcm(2 * frames, 0);
    fill_tone_pcm(pcm, frames, 440.0, 8000.0, sr, 0, 72000);
    // New position starts at 1.5 s (72000): silence, then one clean impulse 0.25 s later.
    const int64_t seek_pos = 72000;
    const int64_t impulse_pos = seek_pos + 12000;
    pcm[2 * impulse_pos] = 16000;
    pcm[2 * impulse_pos + 1] = 16000;

    xc::Engine e(sr, 0);
    auto t = make_pcm_track(e, pcm, frames);
    e.set_track(t, 0);
    e.play(0);
    std::vector<float> buf(2 * 480);
    auto render_paced = [&](int n) {
        for (int i = 0; i < n; ++i) {
            e.render(buf.data(), 480);
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
    };
    render_paced(10);
    std::vector<float> h(64, 0.f);
    h[0] = 1.f;
    CHECK(e.set_eq_ir(h.data(), 64) == XC_OK);
    render_paced(80);  // ~43200 frames: old sine still playing, EQ ramp and pipeline settled
    CHECK(e.test_eq_worker_active());
    CHECK(e.test_eq_latency_ms() > 0);

    // Block the worker with an old-generation convolution result ready to publish, then seek and keep rendering.
    e.test_eq_block(true);
    bool blocked = false;
    for (int i = 0; i < 40 && !blocked; ++i) {
        e.render(buf.data(), 480);
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
        blocked = e.test_eq_wait_blocked(2);
    }
    CHECK(blocked);
    e.seek(seek_pos);
    // Force ring/carry backpressure while the worker is still blocked (M1: no silent input drops).
    for (int i = 0; i < 70; ++i) e.render(buf.data(), 480);
    e.test_eq_release_block();

    std::vector<float> out;
    for (int i = 0; i < 140; ++i) {
        e.render(buf.data(), 480);
        out.insert(out.end(), buf.begin(), buf.end());
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    // Find the new impulse and verify: it survives intact, and no stale pre-seek audio plays beyond the mixer fade.
    size_t peak_idx = 0;
    float peak = 0.f;
    for (size_t i = 0; i < out.size(); i += 2) {
        if (std::fabs(out[i]) > peak) {
            peak = std::fabs(out[i]);
            peak_idx = i / 2;
        }
    }
    const float expected = 16000.f / 32768.f;
    if (peak_idx == 0 || std::fabs(peak - expected) > 0.05f) {
        std::printf("  eq seek impulse peak %.4f (expected %.4f) at frame %zu\n", peak, expected, peak_idx);
    }
    CHECK(peak_idx > 2000);
    CHECK(std::fabs(peak - expected) <= 0.05f);
    // Identity 64-tap target: the impulse is a single sample (neighbours at numerical noise level).
    for (int d = -3; d <= 3; ++d) {
        if (d == 0) continue;
        const size_t j = peak_idx + d;
        if (j < out.size() / 2) CHECK(std::fabs(out[2 * j]) < 0.02f);
    }
    // Old audio may only appear as the intended 15 ms (720-frame) seek crossfade; a leaked old FFT block would add
    // ~2048 frames of steady sine.
    size_t loud_before = 0;
    for (size_t i = 0; i < peak_idx; ++i) {
        if (std::fabs(out[2 * i]) > 0.01f) ++loud_before;
    }
    CHECK(loud_before < 1500);
    for (size_t i = peak_idx + 4; i < out.size() / 2; ++i) {
        if (std::fabs(out[2 * i]) > 0.01f) {
            CHECK(false);
            break;
        }
    }
}

static void test_eq_live_toggle_handoff() {
    const int sr = 48000;
    const int64_t frames = 480000;  // 10 s: the whole toggle test stays well inside the synthetic track
    std::vector<int16_t> pcm(2 * frames, 0);
    fill_tone_pcm(pcm, frames, 440.0, 16000.0, sr);
    const std::vector<double> bass = {6.0, 5.0, 3.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
    const std::vector<float> taps = eq_design_fir(bass, sr, 4096);

    xc::Engine e(sr, 0);
    auto t = make_pcm_track(e, pcm, frames);
    e.set_track(t, 0);
    e.play(0);
    std::vector<float> buf(2 * 480);
    auto render = [&](int n, float* min_peak, float* max_jump, float* tail_rms) {
        float prev_l = 0.f, prev_r = 0.f;
        bool have_prev = false;
        double rms = 0.0;
        int rms_frames = 0;
        for (int i = 0; i < n; ++i) {
            e.render(buf.data(), 480);
            float cb_peak = 0.f;
            for (int k = 0; k < 480; ++k) {
                const float l = buf[2 * k], r = buf[2 * k + 1];
                cb_peak = std::max(cb_peak, std::max(std::fabs(l), std::fabs(r)));
                if (have_prev) {
                    const float j = std::max(std::fabs(l - prev_l), std::fabs(r - prev_r));
                    if (max_jump != nullptr && j > *max_jump) *max_jump = j;
                }
                prev_l = l;
                prev_r = r;
                have_prev = true;
                if (i >= n - 10) {
                    rms += static_cast<double>(l) * l + static_cast<double>(r) * r;
                    ++rms_frames;
                }
            }
            if (min_peak != nullptr && cb_peak < *min_peak) *min_peak = cb_peak;
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
        }
        if (tail_rms != nullptr && rms_frames > 0) {
            *tail_rms = static_cast<float>(std::sqrt(rms / (2.0 * rms_frames)));
        }
    };

    float min_peak = 1.f, max_jump = 0.f, dry_rms = 0.f;
    render(40, &min_peak, &max_jump, &dry_rms);  // warm-up + steady bypass
    CHECK(dry_rms > 0.2f);

    // enable (bypass -> EQ): no silence callback, no click, and the bass curve really takes effect.
    CHECK(e.set_eq_ir(taps.data(), 4096) == XC_OK);
    float en_min = 1.f, en_jump = 0.f, wet_rms = 0.f;
    render(200, &en_min, &en_jump, &wet_rms);
    if (en_min < 0.02f || en_jump > 0.12f) std::printf("  EQ enable handoff: min peak %.4f jump %.4f\n", en_min, en_jump);
    CHECK(en_min > 0.02f);
    CHECK(en_jump < 0.12f);
    CHECK(wet_rms < dry_rms * 0.8f && wet_rms > dry_rms * 0.3f);
    CHECK(e.test_eq_latency_ms() > 0);

    // disable (EQ -> bypass): consume the fade ramp/last fade block and hand off without gap/click.
    CHECK(e.set_eq_ir(nullptr, 0) == XC_OK);
    float dis_min = 1.f, dis_jump = 0.f, bypass_rms = 0.f;
    render(220, &dis_min, &dis_jump, &bypass_rms);
    if (dis_min < 0.02f || dis_jump > 0.12f) std::printf("  EQ disable handoff: min peak %.4f jump %.4f\n", dis_min, dis_jump);
    CHECK(dis_min > 0.02f);
    CHECK(dis_jump < 0.12f);
    CHECK(std::fabs(bypass_rms - dry_rms) < dry_rms * 0.15f);
    CHECK(e.test_eq_latency_ms() == 0);
    CHECK(e.test_eq_bypass_ready());

    // enable again (bypass -> EQ after a completed bypass): both directions covered in one continuous stream.
    CHECK(e.set_eq_ir(taps.data(), 4096) == XC_OK);
    float en2_min = 1.f, en2_jump = 0.f, wet2_rms = 0.f;
    render(200, &en2_min, &en2_jump, &wet2_rms);
    CHECK(en2_min > 0.02f);
    CHECK(en2_jump < 0.12f);
    CHECK(wet2_rms < dry_rms * 0.8f);
}

static void test_eq_rapid_toggle_race() {
    const int sr = 48000;
    const int64_t frames = 480000;
    std::vector<int16_t> pcm(2 * frames, 0);
    fill_tone_pcm(pcm, frames, 440.0, 16000.0, sr);
    std::vector<float> taps(64, 0.f);
    taps[0] = 1.f;

    xc::Engine e(sr, 0);
    auto t = make_pcm_track(e, pcm, frames);
    e.set_track(t, 0);
    e.play(0);
    std::vector<float> buf(2 * 480);
    auto render_paced = [&](int n) {
        for (int i = 0; i < n; ++i) {
            e.render(buf.data(), 480);
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
    };
    render_paced(20);
    CHECK(e.set_eq_ir(taps.data(), 64) == XC_OK);
    render_paced(40);
    CHECK(e.test_eq_worker_active());
    CHECK(e.test_eq_latency_ms() > 0);

    // Deterministic H4 race: block the worker right at the fade-to-bypass completion decision, enable a new preset
    // from the control thread, then release. The worker must not publish bypass_ready/latency 0 over the enable.
    e.test_eq_block_mode(2);
    CHECK(e.set_eq_ir(nullptr, 0) == XC_OK);
    bool blocked = false;
    for (int i = 0; i < 80 && !blocked; ++i) {
        e.render(buf.data(), 480);
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
        blocked = e.test_eq_wait_blocked(2);
    }
    CHECK(blocked);
    std::vector<float> taps2 = taps;
    taps2[0] = 0.5f;
    CHECK(e.set_eq_ir(taps2.data(), 64) == XC_OK);  // enable wins the race window
    e.test_eq_release_block();
    render_paced(50);
    CHECK(e.test_eq_worker_active());
    CHECK(e.test_eq_latency_ms() > 0);
    CHECK(!e.test_eq_bypass_ready());

    // Rapid preset/Flat toggles must settle cleanly in bypass: inactive, bypass_ready, latency 0.
    for (int i = 0; i < 25; ++i) {
        CHECK(e.set_eq_ir(taps.data(), 64) == XC_OK);
        e.render(buf.data(), 480);
        CHECK(e.set_eq_ir(nullptr, 0) == XC_OK);
        e.render(buf.data(), 480);
    }
    CHECK(e.set_eq_ir(nullptr, 0) == XC_OK);
    render_paced(140);
    CHECK(e.test_eq_bypass_ready());
    CHECK(!e.test_eq_worker_active());
    CHECK(e.test_eq_latency_ms() == 0);
}

static void test_output_device_change_rollback() {
    xc::Engine e(48000, 0);
    e.test_set_auto_housekeeping(false);
    e.test_set_fake_device(true);
    e.test_fake_set_available("devA", true);
    e.test_fake_set_available("devB", true);
    e.test_set_fake_latency_base_ms(9);
    CHECK(e.set_output_device("devA") == XC_OK);
    CHECK(e.test_effective_device_id() == "devA");
    CHECK(!e.test_device_fallback());
    CHECK(e.output_latency_ms() == 9);

    std::vector<int16_t> pcm(2 * 96000, 0);
    fill_tone_pcm(pcm, 96000, 440.0, 8000.0, 48000);
    auto t = make_pcm_track(e, pcm, 96000);
    e.set_track(t, 0);
    e.play(0);
    std::vector<float> buf(2 * 480);
    e.render(buf.data(), 480);
    xc_engine_status st{};
    e.status(&st);
    CHECK(st.state == XC_PLAYING);

    // Inject an open/start failure for devB: rollback to the previous working selection and keep playing.
    int attempts = e.test_start_attempts();
    e.test_fake_fail_start(1);
    const int rc = e.set_output_device("devB");
    CHECK(rc != XC_OK);
    CHECK(e.test_start_attempts() == attempts + 2);
    CHECK(e.test_effective_device_id() == "devA");
    CHECK(!e.test_device_fallback());
    CHECK(e.test_is_running());
    e.status(&st);
    CHECK(st.state == XC_PLAYING);
    xc_event ev{};
    CHECK(!e.poll_event(&ev));

    // Successful switch and latency recomputation.
    attempts = e.test_start_attempts();
    CHECK(e.set_output_device("devB") == XC_OK);
    CHECK(e.test_start_attempts() == attempts + 1);
    CHECK(e.test_effective_device_id() == "devB");
    CHECK(e.output_latency_ms() == 9);
    // Same verified effective id is a no-op.
    attempts = e.test_start_attempts();
    CHECK(e.set_output_device("devB") == XC_OK);
    CHECK(e.test_start_attempts() == attempts);

    // Missing requested device falls back to system default and is marked as an unverified fallback.
    CHECK(e.set_output_device("missing") == XC_OK);
    CHECK(e.test_effective_device_id().empty());
    CHECK(e.test_device_fallback());
    // Reconnect: selecting the same requested id again must retry instead of no-op.
    e.test_fake_set_available("missing", true);
    attempts = e.test_start_attempts();
    CHECK(e.set_output_device("missing") == XC_OK);
    CHECK(e.test_start_attempts() > attempts);
    CHECK(e.test_effective_device_id() == "missing");
    CHECK(!e.test_device_fallback());

    // Recovery failure: both the new device attempt and the rollback attempt fail -> PAUSED + exactly one error.
    e.test_fake_fail_start(2);
    attempts = e.test_start_attempts();
    const int rc2 = e.set_output_device("devB");
    CHECK(rc2 != XC_OK);
    CHECK(e.test_start_attempts() == attempts + 2);
    CHECK(!e.test_is_running());
    e.status(&st);
    CHECK(st.state == XC_PAUSED);
    CHECK(e.poll_event(&ev) && ev.type == XC_EV_DEVICE_ERROR);
    CHECK(!e.poll_event(&ev));

    // Explicit retry reopens the previous working selection and resumes playback.
    CHECK(e.play(0) == XC_OK);
    CHECK(e.test_is_running());
    CHECK(e.test_effective_device_id() == "missing");
    CHECK(!e.test_device_fallback());
    e.render(buf.data(), 480);
    e.status(&st);
    CHECK(st.state == XC_PLAYING);
}

// Engine construction/destruction lifecycle regression: sequential engines in one process must never leave stale
// thread/context state or mismatched layout (the JNI crash/hang came from a stale xcore.cpp allocating an old
// sizeof(Engine) while engine.cpp wrote the new layout).
static void test_engine_create_destroy_repeated() {
    std::vector<float> taps(64, 0.f);
    taps[0] = 1.f;
    for (int i = 0; i < 40; ++i) {
        xc_engine* e = xc_engine_create(48000, 0);
        CHECK(e != nullptr);
        if (!e) break;
        if (i % 3 == 0) {
            CHECK(xc_engine_set_eq_ir(e, taps.data(), 64) == XC_OK);
            CHECK(xc_engine_set_eq_ir(e, nullptr, 0) == XC_OK);
        } else if (i % 3 == 1) {
            CHECK(xc_engine_set_output_device(e, "non-existent-device-id") == XC_OK);
            CHECK(xc_engine_set_output_device(e, nullptr) == XC_OK);
        } else {
            xc_output_device devs[4];
            const int32_t n = xc_engine_list_output_devices(e, devs, 4);
            CHECK(n >= 0);
        }
        xc_engine_destroy(e);
    }
}

// ============================================================================================
// Wave 3-A: MP4/AAC native tests
// ============================================================================================

// Always-on parser suite fixture: platform-independent in-tree silent LC AUs (no encoder/MF dependency).
static const testmedia::AacFixture& parser_fixture() {
    static testmedia::AacFixture f = testmedia::synthetic_fixture(48000, 2, 60);
    return f;
}

static bool env_flag_truthy(const char* name) {
    const char* v = std::getenv(name);
    if (!v) return false;
    while (*v == ' ' || *v == '\t' || *v == '\r' || *v == '\n') ++v;
    const char* end = v;
    while (*end) ++end;
    while (end > v && (end[-1] == ' ' || end[-1] == '\t' || end[-1] == '\r' || end[-1] == '\n')) --end;
    const size_t n = static_cast<size_t>(end - v);
    if (n == 1 && v[0] == '1') return true;
    if (n != 4) return false;
    const auto lower = [](char c) {
        return (c >= 'A' && c <= 'Z') ? static_cast<char>(c - 'A' + 'a') : c;
    };
    return lower(v[0]) == 't' && lower(v[1]) == 'r' && lower(v[2]) == 'u' && lower(v[3]) == 'e';
}

// Evaluate both flags independently with OR semantics: "0" for one must never suppress the other.
static bool full_rig_required() {
    return env_flag_truthy("XMUSIC_REQUIRE_FULL_RIG") || env_flag_truthy("XMUSIC_REQUIRE_LC");
}

static void test_requirement_flag_semantics() {
    auto get_env = [](const char* name) -> std::pair<bool, std::string> {
#ifdef _WIN32
        char* v = nullptr;
        size_t n = 0;
        if (_dupenv_s(&v, &n, name) == 0 && v) {
            std::string s(v);
            std::free(v);
            return {true, s};
        }
        return {false, std::string()};
#else
        const char* v = std::getenv(name);
        if (!v) return {false, std::string()};
        return {true, std::string(v)};
#endif
    };
    auto set_env = [](const char* name, const char* value) {
#ifdef _WIN32
        _putenv_s(name, value ? value : "");
#else
        if (value) setenv(name, value, 1);
        else unsetenv(name);
#endif
    };
    const auto o1 = get_env("XMUSIC_REQUIRE_FULL_RIG");
    const auto o2 = get_env("XMUSIC_REQUIRE_LC");
    auto restore = [&] {
        set_env("XMUSIC_REQUIRE_FULL_RIG", o1.first ? o1.second.c_str() : nullptr);
        set_env("XMUSIC_REQUIRE_LC", o2.first ? o2.second.c_str() : nullptr);
    };
    // Conflicting flags: false/0 in one source must not suppress true/1 in the other.
    set_env("XMUSIC_REQUIRE_FULL_RIG", "0");
    set_env("XMUSIC_REQUIRE_LC", "1");
    CHECK(full_rig_required());
    set_env("XMUSIC_REQUIRE_FULL_RIG", "1");
    set_env("XMUSIC_REQUIRE_LC", "0");
    CHECK(full_rig_required());
    set_env("XMUSIC_REQUIRE_FULL_RIG", " FALSE ");
    set_env("XMUSIC_REQUIRE_LC", " TRUE ");
    CHECK(full_rig_required());
    set_env("XMUSIC_REQUIRE_FULL_RIG", "0");
    set_env("XMUSIC_REQUIRE_LC", "false");
    CHECK(!full_rig_required());
    restore();
}

// Centralized required-host/capability acceptance gate for targeted native/JNI acceptance paths.
#if defined(_WIN32)
static bool verify_required_capabilities(const char* context) {
    if (!full_rig_required()) return true;
    const uint32_t required = static_cast<uint32_t>(xc::kDecoderWebmOpus | xc::kDecoderMp4Lc |
                                                   xc::kDecoderAdtsLc | xc::kDecoderWav | xc::kDecoderFlac |
                                                   xc::kDecoderMp3 | xc::kDecoderOggOpus | xc::kDecoderOggVorbis);
    const uint32_t mask = xc_decoder_mask();
    if ((mask & required) != required) {
        std::printf("FAIL full-rig capability gate (%s): mask=0x%x missing=0x%x\n", context, mask,
                    required & ~mask);
        CHECK(false);
        return false;
    }
    return true;
}
#else
static bool verify_required_capabilities(const char* context) {
    if (!full_rig_required()) return true;
    std::printf("FAIL full-rig capability gate (%s): Windows host required\n", context);
    CHECK(false);
    return false;
}
#endif

static void report_skip_or_fail_suite(const char* name) {
    if (full_rig_required()) {
        std::printf("FAIL full-rig suite %s cannot run on this host\n", name);
        CHECK(false);
        return;
    }
    ++skipped_suites;
    std::printf("SKIP %s\n", name);
}
static void skip_suite(const char* name) {
    ++skipped_suites;
    std::printf("SKIP %s\n", name);
}
// Full-rig sub-check gates: reduced rigs may SKIP optional environment checks; full-rig must fail.
static bool sub_check_skip_allowed(const char* what) {
    if (full_rig_required()) {
        std::printf("FAIL full-rig requires %s\n", what);
        CHECK(false);
        return false;
    }
    std::printf("SKIP %s\n", what);
    return true;
}

#if defined(_WIN32)
struct RealFixtures {
    bool tried = false;
    bool ok = false;
    testmedia::AacFixture f48_2, f44_2, f48_1, f44_1;
};
static RealFixtures& real_fixtures() {
    static RealFixtures r;
    if (!r.tried) {
        r.tried = true;
        const bool a = testmedia::try_encoded_fixture(48000, 2, &r.f48_2);
        const bool b = testmedia::try_encoded_fixture(44100, 2, &r.f44_2);
        const bool c = testmedia::try_encoded_fixture(48000, 1, &r.f48_1);
        const bool d = testmedia::try_encoded_fixture(44100, 1, &r.f44_1);
        r.ok = a && b && c && d && r.f48_2.from_encoder && r.f44_2.from_encoder && r.f48_1.from_encoder &&
               r.f44_1.from_encoder && r.f48_2.asc.size() >= 2 && (r.f48_2.asc[0] >> 3) == 2;
        if (!r.ok) {
            if (full_rig_required()) {
                std::printf("FAIL real-LC positive gate: encoder fixture unavailable (pairs %d%d%d%d)\n", a ? 1 : 0,
                            b ? 1 : 0, c ? 1 : 0, d ? 1 : 0);
                CHECK(false);
            } else {
                ++skipped_suites;
                std::printf("SKIP real-LC positive gate: encoder fixture unavailable (pairs %d%d%d%d)\n", a ? 1 : 0,
                            b ? 1 : 0, c ? 1 : 0, d ? 1 : 0);
            }
        }
    }
    return r;
}
static const testmedia::AacFixture& fixture_48_2() { return real_fixtures().f48_2; }
static const testmedia::AacFixture& fixture_44_2() { return real_fixtures().f44_2; }
static const testmedia::AacFixture& fixture_48_1() { return real_fixtures().f48_1; }
static const testmedia::AacFixture& fixture_44_1() { return real_fixtures().f44_1; }
#endif

struct RangeLog {
    std::vector<std::pair<int64_t, int64_t>> ranges;
    int64_t total = 0;
    void add(int64_t a, int64_t b) {
        ranges.push_back({a, b});
        total += b - a;
    }
};

static void fill_bytes(xc::ByteStore& store, const std::vector<uint8_t>& full, int64_t from, int64_t to) {
    if (from < 0) from = 0;
    if (to > static_cast<int64_t>(full.size())) to = static_cast<int64_t>(full.size());
    if (to <= from) return;
    store.write(from, full.data() + from, static_cast<size_t>(to - from));
}

template <typename Op>
static xc::ReadResult drive_mp4(xc::ByteStore& store, const std::vector<uint8_t>& full, Op op, int max_steps,
                                int split, RangeLog* log, bool* hole_ok) {
    xc::Need need;
    for (int steps = 0; steps < max_steps; ++steps) {
        need = xc::Need{};
        xc::ReadResult r = op(need);
        if (r == xc::ReadResult::Yield) {
            // CPU-only continuation: a Yield must never fabricate or retain a byte request.
            if (need.valid()) {
                if (hole_ok) *hole_ok = false;
                return xc::ReadResult::Invalid;
            }
            continue;
        }
        if (r != xc::ReadResult::NeedBytes) return r;
        if (!need.valid() || need.from < 0 || need.to > static_cast<int64_t>(full.size())) {
            if (hole_ok) *hole_ok = false;
            return xc::ReadResult::Invalid;
        }
        if (store.has(need.from, need.to)) {
            // Need must refer to a real hole.
            if (hole_ok) *hole_ok = false;
            return xc::ReadResult::Invalid;
        }
        int64_t to = need.to;
        if (split > 0 && to - need.from > split) to = need.from + split;
        fill_bytes(store, full, need.from, to);
        if (log) log->add(need.from, to);
    }
    return xc::ReadResult::Invalid;
}

static bool intersects_any(const std::vector<std::pair<int64_t, int64_t>>& ranges, int64_t a, int64_t b) {
    for (const auto& r : ranges) {
        if (a < r.second && b > r.first) return true;
    }
    return false;
}

static void test_mp4_progressive_ranges() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = parser_fixture();
    CHECK(f.aus.size() > 20);
    CHECK(f.asc.size() >= 2);

    // Case A: moov-first progressive with elst, stsc runs, stts runs.
    {
        Mp4Options o;
        o.use_elst = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        CHECK(bytes.size() > 600 && ranges.size() == f.aus.size());
        ByteStore store(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        bool hole_ok = true;
        RangeLog log;
        ReadResult r = drive_mp4(store, bytes, [&](Need& n) { return idx.parse(store, n); }, 20000, 0, &log, &hole_ok);
        if (r != ReadResult::Ready) std::printf("  progressive parse r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        CHECK(hole_ok);
        const Mp4Info& mi = idx.info();
        CHECK(mi.object_type == 2 && mi.sample_rate == 48000 && mi.channels == 2 && mi.timescale == 48000);
        CHECK(mi.trim_start_ticks == f.trim_delay_ticks);
        CHECK(mi.presentation_frames48 == f.presentation_frames);
        CHECK(mi.asc_len == f.asc.size() && std::memcmp(mi.asc, f.asc.data(), f.asc.size()) == 0);
        int64_t payload_start = ranges.front().first;
        int64_t payload_end = ranges.back().second;
        for (const auto& rg : log.ranges) {
            CHECK(!(rg.first < payload_end && rg.second > payload_start));  // mdat payload skipped
        }
        CHECK(idx.au_count() == static_cast<int64_t>(f.aus.size()));
        AccessUnit au;
        Need n;
        CHECK(idx.locate(store, 0, au, n) == ReadResult::Ready);
        int start_idx = static_cast<int>((f.trim_delay_ticks + 0) / 1024);
        CHECK(au.offset == ranges[start_idx].first && au.size == f.aus[start_idx].size());
        int expected = static_cast<int>(f.aus.size()) - start_idx;
        int count = 0;
        for (;;) {
            AccessUnit nx;
            ReadResult rr = idx.next(store, nx, n);
            if (rr == ReadResult::End) break;
            CHECK(rr == ReadResult::Ready);
            if (rr != ReadResult::Ready) break;
            CHECK(nx.offset == ranges[start_idx + 1 + count].first);
            if (++count > static_cast<int>(f.aus.size())) break;
        }
        CHECK(count == expected - 1);
        // Split header feeds: parse must retain state across partial box headers.
        ByteStore store2(static_cast<int64_t>(bytes.size()));
        Mp4Index idx2;
        bool hole2 = true;
        RangeLog log2;
        ReadResult r2 =
            drive_mp4(store2, bytes, [&](Need& nn) { return idx2.parse(store2, nn); }, 100000, 37, &log2, &hole2);
        CHECK(r2 == ReadResult::Ready);
        CHECK(hole2);
        CHECK(idx2.info().presentation_frames48 == f.presentation_frames);
        AccessUnit au2;
        Need n2;
        CHECK(idx2.locate(store2, 12345, au2, n2) == ReadResult::Ready);
        int exp = static_cast<int>((f.trim_delay_ticks + 12345) / 1024);
        if (exp >= static_cast<int>(f.aus.size())) exp = static_cast<int>(f.aus.size()) - 1;
        CHECK(au2.offset == ranges[exp].first);
    }

    // Case B: mdat-first / tail moov with co64, elst v1 and extended 64-bit mdat size.
    {
        Mp4Options o;
        o.tail_moov = true;
        o.co64 = true;
        o.elst_v1 = true;
        o.extended_mdat = true;
        o.use_elst = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        bool hole_ok = true;
        RangeLog log;
        ReadResult r = drive_mp4(store, bytes, [&](Need& n) { return idx.parse(store, n); }, 20000, 0, &log, &hole_ok);
        CHECK(r == ReadResult::Ready);
        CHECK(hole_ok);
        CHECK(idx.info().presentation_frames48 == f.presentation_frames);
        CHECK(idx.au_count() == static_cast<int64_t>(f.aus.size()));
        int64_t payload_start = ranges.front().first;
        int64_t payload_end = ranges.back().second;
        for (const auto& rg : log.ranges) {
            CHECK(!(rg.first < payload_end && rg.second > payload_start));
        }
        AccessUnit au;
        Need n;
        CHECK(idx.locate(store, 12345, au, n) == ReadResult::Ready);
        int exp = static_cast<int>((f.trim_delay_ticks + 12345) / 1024);
        if (exp >= static_cast<int>(f.aus.size())) exp = static_cast<int>(f.aus.size()) - 1;
        CHECK(au.offset == ranges[exp].first);
        // co64 was used by builder; verify ownership through a successful decode in test_aac_seek_and_drain.
    }

    // Case C: iTunSMPB trim when no usable edit list is present.
    {
        Mp4Options o;
        o.use_elst = false;
        o.use_itun = true;
        auto bytes = build_mp4(f, o);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(store, n) == ReadResult::Ready);
        CHECK(idx.info().trim_start_ticks == f.trim_delay_ticks);
        CHECK(idx.info().presentation_frames48 == f.presentation_frames);
    }

    // Case D: leading empty edit delay.
    {
        Mp4Options o;
        o.use_elst = true;
        o.leading_empty_edit = true;
        o.empty_edit_ms = 250;
        auto bytes = build_mp4(f, o);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(store, n) == ReadResult::Ready);
        CHECK(idx.info().lead_silence_frames48 == 250 * 48);
        CHECK(idx.total_frames48() == 250 * 48 + f.presentation_frames);
    }
}

static void test_mp4_fragment_ranges() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = parser_fixture();
    const int n = static_cast<int>(f.aus.size());

    // Case A: fragmented with flat sidx, split truns, mixed trex/trun durations.
    Mp4Options o;
    o.fragmented = true;
    o.with_sidx = true;
    o.split_truns = true;
    o.fragment_count = 6;
    std::vector<std::pair<int64_t, int64_t>> ranges;
    auto bytes = build_mp4(f, o, &ranges);
    CHECK(ranges.size() == f.aus.size());
    int fcount = 6;
    int base = n / fcount, rem = n % fcount;
    int frag_start[6], frag_count[6];
    int ia = 0;
    for (int i = 0; i < fcount; ++i) {
        frag_count[i] = base + (i < rem ? 1 : 0);
        frag_start[i] = ia;
        ia += frag_count[i];
    }
    {
        ByteStore store(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        bool hole_ok = true;
        RangeLog parse_log;
        ReadResult r =
            drive_mp4(store, bytes, [&](Need& nn) { return idx.parse(store, nn); }, 5000, 0, &parse_log, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        CHECK(idx.info().fragmented && idx.info().have_sidx);
        CHECK(idx.info().presentation_frames48 == f.presentation_frames);
        for (const auto& rg : parse_log.ranges) CHECK(!intersects_any(ranges, rg.first, rg.second));
        int target_idx = frag_start[3] + 2;
        if (target_idx >= frag_start[4]) target_idx = frag_start[4] - 1;
        int64_t target_frame = static_cast<int64_t>(target_idx) * 1024 - f.trim_delay_ticks + 100;
        if (target_frame < 0) target_frame = 0;
        AccessUnit au;
        Need nn;
        RangeLog locate_log;
        hole_ok = true;
        r = drive_mp4(
            store, bytes, [&](Need& n2) { return idx.locate(store, target_frame, au, n2); }, 5000, 0, &locate_log,
            &hole_ok);
        if (r != ReadResult::Ready) std::printf("  frag locate result %d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready && hole_ok);
        int exp_idx = static_cast<int>((target_frame + f.trim_delay_ticks) / 1024);
        if (exp_idx >= n) exp_idx = n - 1;
        CHECK(au.offset == ranges[exp_idx].first && au.size == f.aus[exp_idx].size());
        // Seeking with sidx must not fetch audio payload bytes of preceding fragments.
        for (const auto& rg : locate_log.ranges) {
            for (int i = 0; i < frag_start[3]; ++i) {
                CHECK(!(rg.first < ranges[i].second && rg.second > ranges[i].first));
            }
        }
        AccessUnit nx;
        int got = 0;
        for (int k = 0; k < 3; ++k) {
            r = drive_mp4(store, bytes, [&](Need& n2) { return idx.next(store, nx, n2); }, 5000, 0, nullptr, &hole_ok);
            if (r != ReadResult::Ready) break;
            CHECK(nx.offset == ranges[exp_idx + k + 1].first);
            ++got;
        }
        CHECK(got >= 1);
        RangeLog val_log;
        hole_ok = true;
        r = drive_mp4(store, bytes, [&](Need& n2) { return idx.validate_all(store, n2); }, 5000, 0, &val_log, &hole_ok);
        if (r != ReadResult::Ready) std::printf("  frag validate result %d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready && hole_ok);
        for (const auto& rg : val_log.ranges) CHECK(!intersects_any(ranges, rg.first, rg.second));
    }

    // Case B: fragmented without sidx (linear moof header scan), tfdt v0, split truns, tilde defaults.
    {
        Mp4Options o2;
        o2.fragmented = true;
        o2.with_sidx = false;
        o2.split_truns = true;
        o2.older_tfdt_v0 = true;
        o2.fragment_count = 5;
        std::vector<std::pair<int64_t, int64_t>> rgs2;
        o2.extended_mdat = true;
        auto b2 = build_mp4(f, o2, &rgs2);
        ByteStore store(static_cast<int64_t>(b2.size()));
        Mp4Index idx;
        bool hole_ok = true;
        RangeLog parse_log;
        ReadResult r =
            drive_mp4(store, b2, [&](Need& nn) { return idx.parse(store, nn); }, 5000, 0, &parse_log, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        CHECK(!idx.info().have_sidx && idx.info().fragmented);
        for (const auto& rg : parse_log.ranges) CHECK(!intersects_any(rgs2, rg.first, rg.second));
        int fc = 5, bs = n / fc, rm = n % fc;
        int fs[5];
        int pos = 0;
        for (int i = 0; i < fc; ++i) {
            fs[i] = pos;
            pos += bs + (i < rm ? 1 : 0);
        }
        int t_idx = fs[3] + 1;
        int64_t tf = static_cast<int64_t>(t_idx) * 1024 - f.trim_delay_ticks + 50;
        AccessUnit au;
        Need nn;
        RangeLog loc_log;
        hole_ok = true;
        r = drive_mp4(
            store, b2, [&](Need& n2) { return idx.locate(store, tf, au, n2); }, 5000, 0, &loc_log, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        int exp_idx = static_cast<int>((tf + f.trim_delay_ticks) / 1024);
        if (exp_idx >= n) exp_idx = n - 1;
        CHECK(au.offset == rgs2[exp_idx].first);
        for (const auto& rg : loc_log.ranges) {
            for (int i = 0; i < fs[3]; ++i) CHECK(!(rg.first < rgs2[i].second && rg.second > rgs2[i].first));
        }
        RangeLog val_log;
        hole_ok = true;
        r = drive_mp4(store, b2, [&](Need& n2) { return idx.validate_all(store, n2); }, 10000, 0, &val_log, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        ByteStore s3(static_cast<int64_t>(b2.size()));
        Mp4Index i3;
        hole_ok = true;
        r = drive_mp4(s3, b2, [&](Need& n2) { return i3.parse(s3, n2); }, 100000, 53, nullptr, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        // Extended 64-bit mdat header split across one-byte fills (M6 + R24): drive validation so both
        // halves of the extended mdat header are actually requested, not just the first moof header.
        ByteStore s4(static_cast<int64_t>(b2.size()));
        Mp4Index i4;
        hole_ok = true;
        RangeLog l4;
        r = drive_mp4(s4, b2, [&](Need& n2) { return i4.parse(s4, n2); }, 100000, 1, &l4, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        auto mdats2 = top_level_boxes(b2, "mdat");
        CHECK(!mdats2.empty());
        if (!mdats2.empty()) {
            r = drive_mp4(s4, b2, [&](Need& n2) { return i4.validate_all(s4, n2); }, 2000000, 1, &l4, &hole_ok);
            CHECK(r == ReadResult::Ready && hole_ok);
            for (int half = 0; half < 2; ++half) {
                for (int k = 0; k < 8; ++k) {
                    const int64_t at = mdats2[0].first + half * 8 + k;
                    bool covered = false;
                    for (const auto& rg : l4.ranges) {
                        if (rg.first <= at && rg.second > at) { covered = true; break; }
                    }
                    if (!covered) std::printf("  M6 extended mdat byte %d not requested\n", half * 8 + k);
                    CHECK(covered);
                }
            }
        }
    }

    // Case C: Track-level bounded next_fetch, fragmented seek without preceding audio, evicted AU refetch.
    {
        std::vector<std::pair<int64_t, int64_t>> rgs;
        auto b = build_mp4(f, o, &rgs);
        auto sh = std::make_shared<xc::Shared>();
        xc::Track t(21, sh, static_cast<int64_t>(b.size()), 0, true);
        // Feed only the header/sidx ranges that parse asks for.
        {
            ByteStore tmp(static_cast<int64_t>(b.size()));
            Mp4Index ti;
            RangeLog hlog;
            bool hk = true;
            drive_mp4(tmp, b, [&](Need& nn) { return ti.parse(tmp, nn); }, 5000, 0, &hlog, &hk);
            for (const auto& rg : hlog.ranges) {
                CHECK(t.feed(rg.first, b.data() + rg.first, static_cast<size_t>(rg.second - rg.first)) == XC_OK);
            }
        }
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0 && ti.clusters == 0 && ti.pre_skip == 0 && ti.channels == 2);
        int t_idx = frag_start[3] + 6;
        if (t_idx >= frag_start[4]) t_idx = frag_start[4] - 1;
        int64_t tf = static_cast<int64_t>(t_idx) * 1024 - f.trim_delay_ticks + 100;
        if (tf < 0) tf = 0;
        t.set_role_position_and_bump(t.op_role(), tf);
        int loops = 0;
        while (loops < 5000) {
            int64_t from = 0, to = 0;
            if (!t.next_fetch(4096, &from, &to)) break;
            CHECK(to > from && to <= static_cast<int64_t>(b.size()));
            CHECK(to - from <= 4096);
            for (int i = 0; i < frag_start[3]; ++i) {
                CHECK(!(from < rgs[i].second && to > rgs[i].first));
            }
            CHECK(t.feed(from, b.data() + from, static_cast<size_t>(to - from)) == XC_OK);
            ++loops;
        }
        CHECK(loops > 0 && loops < 5000);
        CHECK(t.init_size() == 0);
        int64_t off = 0, cs = 0, ce = 0;
        CHECK(t.cluster_at(0, &off, &cs, &ce) == XC_ERR_STATE);
    }
#if defined(_WIN32)
    {
        if ((xc_decoder_mask() & static_cast<uint32_t>(kDecoderMp4Lc)) == 0) {
            if (full_rig_required()) {
                std::printf("FAIL fragment evicted-AU decode gate (required full-rig MF LC unavailable)\n");
                CHECK(false);
            }
            skip_suite("fragment evicted-AU decode gate (MF LC unavailable)");
        } else {
            // Evicted AU bytes refetched and decoded.
            auto sh = std::make_shared<xc::Shared>();
            xc::Track t(22, sh, static_cast<int64_t>(bytes.size()), 0, true);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.header_ready && ti.error == 0 && ti.channels == 2 && ti.sample_rate == 48000);
            xc::MtaThreadScope mta_scope;
            CHECK(mta_scope.ok());
            if (mta_scope.ok()) {
                xc::DecoderContext ctx;
                int64_t total = f.presentation_frames;
                for (int i = 0; i < 200; ++i) {
                    if (!t.decode_some(0, total, 64, &ctx)) break;
                }
                t.info(&ti);
                CHECK(ti.error == 0);
                CHECK(ti.duration_samples == total);
                CHECK(t.orig.first_missing(0, total) == total);
                int au_idx = n / 2;
                auto ar = ranges[au_idx];
                int64_t probe_frame = static_cast<int64_t>(au_idx) * 1024 - f.trim_delay_ticks + 10;
                if (probe_frame < 0) probe_frame = 0;
                if (probe_frame >= total) probe_frame = total - 1;
                // Drop PCM and the AU bytes.
                t.orig.evict_outside(0, 0, &sh->retirer, &sh->gen);
                sh->retirer.collect(~0ull, true);
                t.forget_bytes_for_test(ar.first, ar.second);
                t.set_role_position_and_bump(t.op_role(), probe_frame);
                bool refetched = false;
                for (int k = 0; k < 1000; ++k) {
                    int64_t from = 0, to = 0;
                    if (!t.next_fetch(4096, &from, &to)) break;
                    CHECK(to - from <= 4096);
                    if (from < ar.second && to > ar.first) refetched = true;
                    CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                }
                CHECK(refetched);
                int64_t block = (probe_frame / 960) * 960;
                for (int k = 0; k < 100; ++k) {
                    if (!t.decode_some(block, std::min(total, block + 4800), 64, &ctx)) break;
                }
                CHECK(t.orig.ready_run(block, 960) == 960);
            }
        }
    }
#else
    report_skip_or_fail_suite("fragment evicted-AU decode gate (non-Windows MF unavailable)");
#endif
}

static void test_mp4_invalid_tables() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = parser_fixture();
    std::vector<uint8_t> valid = build_mp4(f, Mp4Options{});
    auto expect_reject = [&](const std::vector<uint8_t>& b, const char* name) {
        ByteStore st(static_cast<int64_t>(b.size()));
        st.write(0, b.data(), b.size());
        Mp4Index idx;
        Need n;
        ReadResult r = idx.parse(st, n);
        if (r == ReadResult::NeedBytes) {
            std::printf("  invalid %s: unexpected NeedBytes [%lld,%lld)\n", name, static_cast<long long>(n.from),
                        static_cast<long long>(n.to));
            CHECK(false);
        }
        if (!(r == ReadResult::Invalid || r == ReadResult::Unsupported)) {
            std::printf("  invalid %s: r=%d err=%s\n", name, (int)r, idx.last_error().c_str());
        }
        CHECK(r == ReadResult::Invalid || r == ReadResult::Unsupported);
    };
    auto expect_reject_validate = [&](const std::vector<uint8_t>& b, const char* name) {
        // Drive parse + validate_all across sparse NeedBytes requests (complete store): malformed fragments
        // must surface as Invalid/Unsupported rather than being accepted at header parse.
        bool rejected = false;
        for (int split = 0; split < 2 && !rejected; ++split) {
            ByteStore st(static_cast<int64_t>(b.size()));
            Mp4Index idx;
            Need n;
            ReadResult r = ReadResult::NeedBytes;
            int steps = 0;
            for (;;) {
                n = Need{};
                r = idx.parse(st, n);
                if (r != ReadResult::NeedBytes) break;
                if (!n.valid() || n.from < 0 || n.to > static_cast<int64_t>(b.size()) || st.has(n.from, n.to) ||
                    ++steps > 100000) {
                    r = ReadResult::Invalid;
                    break;
                }
                int64_t to = n.to;
                if (split == 1 && to - n.from > 64) to = n.from + 64;
                st.write(n.from, b.data() + n.from, static_cast<size_t>(to - n.from));
            }
            if (r == ReadResult::Invalid || r == ReadResult::Unsupported) {
                rejected = true;
                break;
            }
            if (r != ReadResult::Ready) continue;
            for (;;) {
                n = Need{};
                r = idx.validate_all(st, n);
                if (r != ReadResult::NeedBytes) break;
                if (!n.valid() || n.from < 0 || n.to > static_cast<int64_t>(b.size()) || st.has(n.from, n.to) ||
                    ++steps > 100000) {
                    r = ReadResult::Invalid;
                    break;
                }
                int64_t to = n.to;
                if (split == 1 && to - n.from > 64) to = n.from + 64;
                st.write(n.from, b.data() + n.from, static_cast<size_t>(to - n.from));
            }
            if (r == ReadResult::Invalid || r == ReadResult::Unsupported) rejected = true;
        }
        if (!rejected) std::printf("  invalid(validate) %s: not rejected\n", name);
        CHECK(rejected);
    };
    {
        auto t = valid;
        t.resize(t.size() * 3 / 5);
        expect_reject(t, "truncated");
    }
    {
        std::vector<uint8_t> b = {0, 0, 0, 4, 'f', 't', 'y', 'p', 0, 0, 0, 0};
        expect_reject(b, "false ftyp");
        ByteStore st(static_cast<int64_t>(b.size()));
        st.write(0, b.data(), b.size());
        Need n;
        CHECK(Mp4Index::sniff(st, n) == 0);
        auto sh = std::make_shared<xc::Shared>();
        xc::Track tr(31, sh, static_cast<int64_t>(b.size()), 0, true);
        CHECK(tr.feed(0, b.data(), b.size()) == XC_ERR_FORMAT);
        xc_track_info ti{};
        tr.info(&ti);
        CHECK(!ti.header_ready && ti.error != 0);
    }
    {
        std::vector<uint8_t> b = {0x7F, 0xFF, 0xFF, 0xFF, 'f', 't', 'y', 'p', 0, 0, 0, 0};
        expect_reject(b, "ftyp size overflow");
    }
    {
        // True 64-bit size sentinel 00 00 00 01 with overflowing largesize.
        std::vector<uint8_t> b = {0, 0, 0, 1, 'f', 't', 'y', 'p', 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};
        expect_reject(b, "largesize overflow");
    }
    {
        // C1: extended ftyp whose 64-bit size is exactly the 16-byte header leaves no major brand.
        std::vector<uint8_t> b = {0, 0, 0, 1, 'f', 't', 'y', 'p', 0, 0, 0, 0, 0, 0, 0, 16};
        expect_reject(b, "short extended ftyp");
    }
    {
        Mp4Options o;
        o.encrypted = true;
        expect_reject(build_mp4(f, o), "encrypted stsd");
    }
    {
        Mp4Options o;
        o.bad_descriptor = true;
        expect_reject(build_mp4(f, o), "bad esds descriptor");
    }
    {
        Mp4Options o;
        o.unsupported_edit_rate = true;
        expect_reject(build_mp4(f, o), "edit rate");
    }
    {
        Mp4Options o;
        o.nonzero_ctts = true;
        expect_reject(build_mp4(f, o), "ctts");
    }
    {
        Mp4Options o;
        o.video_track = true;
        expect_reject(build_mp4(f, o), "video track");
    }
    // H6/M8 negative fixtures: every unsupported/conflicting metadata case is rejected.
    {
        Mp4Options o;
        o.missing_dref = true;
        expect_reject(build_mp4(f, o), "missing dref");
    }
    {
        Mp4Options o;
        o.external_dref = true;
        expect_reject(build_mp4(f, o), "external dref");
    }
    {
        Mp4Options o;
        o.protection_metadata = true;
        expect_reject(build_mp4(f, o), "sample entry protection metadata");
    }
    {
        Mp4Options o;
        o.malformed_edts = true;
        expect_reject(build_mp4(f, o), "malformed edts child");
    }
    {
        Mp4Options o;
        o.trailing_stsc_run = true;
        expect_reject(build_mp4(f, o), "trailing stsc run");
    }
    {
        Mp4Options o;
        o.use_elst = false;
        o.use_itun = true;
        o.bad_itun_padding = true;
        expect_reject(build_mp4(f, o), "contradictory iTunSMPB padding");
    }
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.trex_desc2 = true;
        expect_reject_validate(build_mp4(f, o), "trex description 2");
    }
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.extra_traf = true;
        expect_reject_validate(build_mp4(f, o), "extra traf");
    }
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.split_truns = true;
        o.overlapping_split_truns = true;
        expect_reject_validate(build_mp4(f, o), "overlapping trun extents");
    }
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.truncate_trun = true;
        expect_reject_validate(build_mp4(f, o), "truncated trun offset field");
    }
    {
        // H6: nonzero first fragment tfdt without a matching/covering edit is rejected.
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.tfdt_bias = 2048;
        expect_reject_validate(build_mp4(f, o), "nonzero first tfdt without edit");
    }
    // M7: ASC parsing rejects unsupported dependencies, distinguishes explicitly absent SBR, and rejects
    // truncated/ambiguous extensions.
    {
        AacFixture a = f;
        a.asc = lc_asc(48000, 2);
        CHECK(a.asc.size() == 2);
        // dependsOnCoreCoder flag set without the required 14-bit delay.
        uint16_t bits = static_cast<uint16_t>((static_cast<uint16_t>(a.asc[0]) << 8) | a.asc[1]);
        bits = static_cast<uint16_t>(bits | 0x0002);  // bit 14 (dependsOnCoreCoder)
        a.asc[0] = static_cast<uint8_t>(bits >> 8);
        a.asc[1] = static_cast<uint8_t>(bits);
        expect_reject(build_mp4(a, Mp4Options{}), "ASC dependsOnCoreCoder");
    }
    {
        // Complete sync extension with SBR explicitly absent is accepted as AAC-LC.
        AacFixture a = f;
        testmedia::BitWriter w;
        const std::vector<uint8_t> base_asc = lc_asc(48000, 2);
        for (uint8_t byte : base_asc) {
            for (int b = 7; b >= 0; --b) w.put((byte >> b) & 1u, 1);
        }
        w.put(0x2B7, 11);
        w.put(5, 5);
        w.put(0, 1);  // sbrPresentFlag = 0
        a.asc = w.finish();
        CHECK(a.asc.size() >= 4);
        std::vector<uint8_t> bytes = build_mp4(a, Mp4Options{});
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        // Same extension with sbrPresentFlag = 1 is unsupported HE-AAC.
        w = testmedia::BitWriter();
        for (uint8_t byte : base_asc) {
            for (int b = 7; b >= 0; --b) w.put((byte >> b) & 1u, 1);
        }
        w.put(0x2B7, 11);
        w.put(5, 5);
        w.put(1, 1);
        a.asc = w.finish();
        expect_reject(build_mp4(a, Mp4Options{}), "ASC SBR present");
        // Ambiguous/truncated non-zero remaining bits after GASpecificConfig.
        a.asc = base_asc;
        a.asc.push_back(0x57);
        expect_reject(build_mp4(a, Mp4Options{}), "ASC truncated extension bits");
        // Truncated extension marker with fewer than 11 bits remaining must not read zero-padded sync.
        a.asc = base_asc;
        a.asc.push_back(0x02);
        expect_reject(build_mp4(a, Mp4Options{}), "ASC partial sync extension");
    }    {
        Mp4Options o;
        o.elst_v1 = true;
        o.elst_v1_max = true;
        expect_reject(build_mp4(f, o), "v1 edit maxima");
    }
    {
        Mp4Options o;
        o.media_timescale = 0xFFFFFFFFu;
        expect_reject(build_mp4(f, o), "extreme mdhd timescale");
    }
    // H9: checked time helpers and overflowing fetch limits.
    {
        int64_t v = 0;
        CHECK(!mp4_ticks_to_frames48(std::numeric_limits<int64_t>::max(), 1, &v));
        CHECK(!mp4_frames48_to_ticks(std::numeric_limits<int64_t>::max(), 0x7FFFFFFFu, &v));
        CHECK(mp4_ticks_to_frames48(86400LL * 0x7FFFFFFFLL, 0x7FFFFFFFu, &v) && v == 86400LL * 48000);
        Mp4Options o;
        o.use_elst = false;  // unproven path exercises lim_ms guard without clip
        o.fragmented = true;
        o.with_sidx = false;
        auto bytes = build_mp4(f, o);
        auto sh = std::make_shared<xc::Shared>();
        xc::Track t(90, sh, static_cast<int64_t>(bytes.size()), 0, true);
        t.set_fetch_limit_ms(std::numeric_limits<int64_t>::max());
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        for (int k = 0; k < 200; ++k) {
            int64_t from = 0, to = 0;
            if (!t.next_fetch(65536, &from, &to)) break;
            CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(bytes.size()) && to - from <= 65536);
        }
        auto webm = tone_webm();
        xc::Track tw(91, sh, static_cast<int64_t>(webm.size()), 0);
        tw.set_fetch_limit_ms(std::numeric_limits<int64_t>::max());
        CHECK(tw.feed(0, webm.data(), webm.size()) == XC_OK);
        for (int k = 0; k < 200; ++k) {
            int64_t from = 0, to = 0;
            if (!tw.next_fetch(65536, &from, &to)) break;
            CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(webm.size()) && to - from <= 65536);
        }
    }
    // Zero-progress / sparse hole discipline: every Need is a real hole and the parse terminates.
    {
        ByteStore st(static_cast<int64_t>(valid.size()));
        Mp4Index idx;
        Need n;
        ReadResult r = idx.parse(st, n);
        CHECK(r == ReadResult::NeedBytes && n.valid() && !st.has(n.from, n.to));
        int steps = 0;
        while (r == ReadResult::NeedBytes && steps < 200) {
            CHECK(n.valid() && n.from >= 0 && n.to <= static_cast<int64_t>(valid.size()));
            CHECK(!st.has(n.from, n.to));
            st.write(n.from, valid.data() + n.from, static_cast<size_t>(n.to - n.from));
            ++steps;
            n = Need{};
            r = idx.parse(st, n);
        }
        CHECK(r == ReadResult::Ready && steps <= 40);
        // Calling parse again on the complete store never asks for bytes or loops.
        for (int k = 0; k < 5; ++k) {
            Need nn;
            CHECK(idx.parse(st, nn) == ReadResult::Ready);
        }
    }
    // Host tracks disable MP4 routing.
    {
        xc_track* ht = xc_host_track_create(static_cast<int64_t>(valid.size()), 0);
        CHECK(ht != nullptr);
        if (ht) {
            CHECK(xc_track_feed(ht, 0, valid.data(), valid.size()) == XC_ERR_FORMAT);
            xc_track_release(ht);
        }
    }
}

static int64_t fixture_frames48(const testmedia::AacFixture& f);

static uint32_t rd_be32(const std::vector<uint8_t>& b, size_t off) {
    return (static_cast<uint32_t>(b[off]) << 24) | (static_cast<uint32_t>(b[off + 1]) << 16) |
           (static_cast<uint32_t>(b[off + 2]) << 8) | b[off + 3];
}
static void wr_be32(std::vector<uint8_t>& b, size_t off, uint32_t v) {
    b[off] = static_cast<uint8_t>(v >> 24);
    b[off + 1] = static_cast<uint8_t>(v >> 16);
    b[off + 2] = static_cast<uint8_t>(v >> 8);
    b[off + 3] = static_cast<uint8_t>(v);
}
static void wr_be64(std::vector<uint8_t>& b, size_t off, uint64_t v) {
    wr_be32(b, off, static_cast<uint32_t>(v >> 32));
    wr_be32(b, off + 4, static_cast<uint32_t>(v));
}

static void test_engine_foreign_tracks() {
    using namespace xc;
    using namespace testmedia;
    xc_engine* e1 = xc_engine_create(48000, 0);
    xc_engine* e2 = xc_engine_create(48000, 0);
    CHECK(e1 && e2);
    if (!e1 || !e2) {
        if (e1) xc_engine_destroy(e1);
        if (e2) xc_engine_destroy(e2);
        return;
    }
    xc_track* t = xc_track_create(e1, 65536, 0);
    CHECK(t != nullptr);
    if (t) {
        CHECK(xc_engine_set_track(e2, t, 0) == XC_ERR_ARG);
        CHECK(xc_engine_set_next(e2, t) == XC_ERR_ARG);
        CHECK(xc_engine_set_track(e1, t, 0) == XC_OK);
        xc_engine_destroy(e2);
        xc_engine_destroy(e1);
        xc_track_release(t);
    } else {
        xc_engine_destroy(e2);
        xc_engine_destroy(e1);
    }
    // C2: 8 GiB cap enforced at the public MP4-enabled entry before allocating/feeding.
    xc_engine* e3 = xc_engine_create(48000, 0);
    CHECK(e3 != nullptr);
    if (e3) {
        xc_track* over = xc_track_create(e3, (8ll << 30) + 1, 0);
        CHECK(over == nullptr);
        xc_track* max = xc_track_create(e3, std::numeric_limits<int64_t>::max(), 0);
        CHECK(max == nullptr);
        // Exactly 8 GiB is accepted without feeding bytes: header not ready, no error until stream is fed.
        xc_track* exact = xc_track_create(e3, 8ll << 30, 0);
        CHECK(exact != nullptr);
        if (exact) {
            xc_track_info ti{};
            xc_track_info_get(exact, &ti);
            CHECK(ti.header_ready == 0 && ti.error == 0 && ti.content_length == (8ll << 30));
            xc_track_release(exact);
        }
        // Host WebM semantics are not given the MP4 cap; only ByteStore overflow is rejected.
        xc_track* host = xc_host_track_create(2ll << 30, 0);
        CHECK(host != nullptr);
        if (host) xc_track_release(host);
        xc_track* host_over = xc_host_track_create(std::numeric_limits<int64_t>::max(), 0);
        CHECK(host_over == nullptr);
        xc_engine_destroy(e3);
    }
    // C2 direct Track constructor guard: no ByteStore pages / overflow for an oversized MP4-enabled resource.
    {
        auto sh = std::make_shared<xc::Shared>();
        xc::Track tr(1, sh, std::numeric_limits<int64_t>::max(), 0, true);
        xc_track_info ti{};
        tr.info(&ti);
        CHECK(!ti.header_ready && ti.error == XC_ERR_FORMAT && ti.content_length == 0);
    }
    // H8: initial fetch is capped by max_len even with a large indexEnd; split magic requests only the hole.
    {
        auto sh = std::make_shared<xc::Shared>();
        xc::Track t(2, sh, 1ll << 20, 512 * 1024, true);
        int64_t from = 0, to = 0;
        CHECK(t.next_fetch(128 * 1024, &from, &to));
        CHECK(from == 0 && to - from <= 128 * 1024);
        const uint8_t magic[2] = {0x1A, 0x45};
        CHECK(t.feed(0, magic, 2) == XC_OK);
        CHECK(t.next_fetch(128 * 1024, &from, &to));
        CHECK(from >= 2 && to > from && to - from <= 128 * 1024 && to <= (1ll << 20));
        // Prefilled AU prefix longer than maxLen still exposes the missing suffix. M11: use >= 256-byte AUs
        // so prefix=100 is genuinely greater than maxLen=64.
        auto f = parser_fixture();
        for (auto& au : f.aus) {
            if (au.size() < 256) au.resize(256, 0);
        }
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto m2 = build_mp4(f, Mp4Options{}, &ranges);
        const auto& rg = ranges[10];
        CHECK(rg.second - rg.first >= 256);
        const int64_t prefix = 100;
        // Drop the AU tail and ask for the exact AU window with a tiny maxLen; missing suffix is returned.
        xc::Track t3(4, sh, static_cast<int64_t>(m2.size()), 0, true);
        CHECK(t3.feed(0, m2.data(), m2.size()) == XC_OK);
        t3.forget_bytes_for_test(rg.first + prefix, rg.second);
        t3.set_role_position_and_bump(t3.op_role(), static_cast<int64_t>(10) * 1024);
        t3.set_fetch_limit_ms(30000);
        int64_t a = 0, b = 0;
        CHECK(t3.next_fetch(64, &a, &b));
        CHECK(a == rg.first + prefix && b > a && b - a <= 64 && b <= rg.second);
    }
}

#if defined(_WIN32)
static void test_aac_mf_protocol() {
    using namespace xc;
    using namespace testmedia;
    RealFixtures& rf = real_fixtures();
    const bool dec_lc = (xc_decoder_mask() & static_cast<uint32_t>(kDecoderMp4Lc)) != 0;
    if (!rf.ok || !dec_lc) {
        if (full_rig_required()) {
            CHECK(rf.ok);
            CHECK(dec_lc);
        }
        if (!full_rig_required()) {
            std::printf("  M2 MF protocol gate detail: real-LC unavailable, encoder=%d decoder=%d\n", rf.ok ? 1 : 0,
                        dec_lc ? 1 : 0);
        }
        skip_suite("M2 MF protocol gate (real-LC unavailable)");
        return;
    }
    // M2 alignment flag normalization: bytes power-of-two -> MF mask; masks kept; invalid fails closed.
    {
        uint32_t fl = 99;
        CHECK(aac_test_normalize_alignment(0, &fl) && fl == 0);
        CHECK(aac_test_normalize_alignment(1, &fl) && fl == 1);
        CHECK(aac_test_normalize_alignment(2, &fl) && fl == 1);
        CHECK(aac_test_normalize_alignment(4, &fl) && fl == 3);
        CHECK(aac_test_normalize_alignment(16, &fl) && fl == 15);
        CHECK(aac_test_normalize_alignment(3, &fl) && fl == 3);
        CHECK(aac_test_normalize_alignment(15, &fl) && fl == 15);
        CHECK(!aac_test_normalize_alignment(6, &fl));
        CHECK(!aac_test_normalize_alignment(0xFFFFFFFFu, &fl));
    }
    const int info_calls_before = aac_test_input_info_calls();
    const AacFixture& f = rf.f48_2;
    AacConfig cfg;
    cfg.sample_rate = f.rate;
    cfg.channels = f.channels;
    std::memcpy(cfg.asc, f.asc.data(), f.asc.size());
    cfg.asc_len = static_cast<uint32_t>(f.asc.size());
    {
    MtaThreadScope scope;
    CHECK(scope.ok());
    if (!scope.ok()) return;
    // Delayed output + EOS -> DRAIN -> pull until NEED_MORE_INPUT -> END_STREAMING path.
    {
        DecoderContext ctx;
        std::string err;
        CHECK(ctx.configure(cfg, 128, 48000, 0, &err));
        std::vector<int16_t> out;
        int64_t total_frames = 0;
        int finish_frames = 0;
        for (int i = 0; i < 2; ++i) {
            std::vector<int16_t> pcm;
            int64_t start = 0;
            bool got = false;
            CHECK(ctx.decode_au(f.aus[i].data(), static_cast<uint32_t>(f.aus[i].size()),
                                static_cast<int64_t>(i) * 1024, 1024, static_cast<uint32_t>(f.rate),
                                static_cast<int64_t>(i) * 1024, pcm, &start, &got));
            total_frames += static_cast<int64_t>(pcm.size() / 2);
            if (got) out.insert(out.end(), pcm.begin(), pcm.end());
        }
        std::vector<int16_t> tail;
        int64_t tstart = 0;
        bool tgot = false;
        CHECK(ctx.finish(tail, &tstart, &tgot));
        finish_frames = static_cast<int>(tail.size() / 2);
        CHECK(ctx.finished());
        // Two 1024-frame AUs with 128-frame presentation origin => 1920 output frames at 48 kHz.
        CHECK(total_frames + finish_frames == 1920);
        std::printf("  M2 delayed/drain: per-AU=%lld finish=%d total=%lld\n", (long long)total_frames, finish_frames,
                    (long long)(total_frames + finish_frames));
        // Reset (FLUSH) makes a later decode restart cleanly on a new absolute grid position.
        ctx.reset();
        std::vector<int16_t> pcm2;
        int64_t s2 = 0;
        bool g2 = false;
        CHECK(ctx.decode_au(f.aus[1].data(), static_cast<uint32_t>(f.aus[1].size()), 1024, 1024,
                            static_cast<uint32_t>(f.rate), 1024, pcm2, &s2, &g2));
        CHECK(ctx.error().empty());
        aac_test_reset_hooks();
    }
    // Rejected negotiated rate change (stream change invalidates the 48 kHz timeline) releases lease/transform.
    {
        aac_test_set_negotiated_rate_delta(1);
        DecoderContext bad;
        std::string err;
        CHECK(bad.configure(cfg, 128, 48000, 0, &err));
        std::vector<int16_t> pcm;
        int64_t start = 0;
        bool got = false;
        CHECK(!bad.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 0, 1024,
                             static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
        CHECK(bad.error_kind() == DecoderErrorKind::Unsupported);
        CHECK(bad.error().find("negotiated rate/channel change") != std::string::npos);
        aac_test_reset_hooks();
        DecoderContext good;
        CHECK(good.configure(cfg, 128, 48000, 0, &err));
        pcm.clear(); start = 0; got = false;
        CHECK(good.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 0, 1024,
                             static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
        CHECK(good.error().empty());
        CHECK(aac_test_input_info_calls() > info_calls_before);
        CHECK(aac_test_last_input_alignment() >= 0);
    }
    // R24: stream-change rate rejection AFTER an accepted input (not initial negotiation).
    {
        DecoderContext cr;
        std::string err;
        CHECK(cr.configure(cfg, 128, 48000, 0, &err));
        std::vector<int16_t> pcm;
        int64_t start = 0;
        bool got = false;
        CHECK(cr.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 0, 1024,
                           static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
        aac_test_set_negotiated_rate_delta(1);
        // M6: inject the actual ProcessOutput stream-change status instead of calling selection directly.
        aac_test_set_process_output_failure(static_cast<int64_t>(0xC00D6D61LL));
        pcm.clear(); start = 0; got = false;
        CHECK(!cr.decode_au(f.aus[1].data(), static_cast<uint32_t>(f.aus[1].size()), 1024, 1024,
                            static_cast<uint32_t>(f.rate), 1024, pcm, &start, &got));
        CHECK(cr.error_kind() == DecoderErrorKind::Unsupported);
        CHECK(cr.error().find("negotiated rate/channel change") != std::string::npos);
        aac_test_reset_hooks();  // clears all one-shot flags including output hook and rate delta
    }
    // M5/M6: negotiation failures (enumeration, SetInputType, SetOutputType) keep the Runtime category
    // during initial setup, and a stream-change status returned through ProcessOutput renegotiates.
    {
        for (int which = 0; which < 3; ++which) {
            {
                DecoderContext cn;
                std::string err;
                if (which == 0) aac_test_set_enum_output_failure(static_cast<int64_t>(E_OUTOFMEMORY));
                else if (which == 1) aac_test_set_input_type_failure(static_cast<int64_t>(MF_E_SHUTDOWN));
                else aac_test_set_output_type_failure(static_cast<int64_t>(E_OUTOFMEMORY));
                CHECK(cn.configure(cfg, 128, 48000, 0, &err));
                std::vector<int16_t> pcm;
                int64_t start = 0;
                bool got = false;
                CHECK(!cn.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 0, 1024,
                                    static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
                CHECK(cn.error_kind() == DecoderErrorKind::Runtime);
                aac_test_reset_hooks();
            }
            CHECK(aac_test_active_transforms() == 0);
            CHECK(aac_test_active_samples() == 0);
            CHECK(aac_test_active_buffers() == 0);
            CHECK(aac_test_lease_count() == 0);
        }
        for (int which = 0; which < 2; ++which) {
            {
                DecoderContext cs;
                std::string err;
                CHECK(cs.configure(cfg, 128, 48000, 0, &err));
                std::vector<int16_t> pcm;
                int64_t start = 0;
                bool got = false;
                CHECK(cs.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 0, 1024,
                                   static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
                pcm.clear(); start = 0; got = false;
                if (which == 0) aac_test_force_stream_change_once();
                else aac_test_set_process_output_failure(static_cast<int64_t>(0xC00D6D61LL));
                CHECK(cs.decode_au(f.aus[1].data(), static_cast<uint32_t>(f.aus[1].size()), 1024, 1024,
                                   static_cast<uint32_t>(f.rate), 1024, pcm, &start, &got));
                CHECK(cs.error().empty());
                aac_test_reset_hooks();
            }
            CHECK(aac_test_active_transforms() == 0);
            CHECK(aac_test_active_samples() == 0);
            CHECK(aac_test_active_buffers() == 0);
            CHECK(aac_test_lease_count() == 0);
        }
    }
    // R15: failure after media-type creation on the last active lease releases local COM types before the
    // lease/module drops; counters drain when the context leaves scope.
    {
        {
            DecoderContext cm;
            std::string err;
            CHECK(cm.configure(cfg, 128, 48000, 0, &err));
            aac_test_set_fail_after_media_type(true);
            std::vector<int16_t> pcm;
            int64_t start = 0;
            bool got = false;
            CHECK(!cm.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 0, 1024,
                                static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
            CHECK(cm.error_kind() == DecoderErrorKind::Runtime);
            aac_test_reset_hooks();
        }
        CHECK(aac_test_lease_count() == 0);
        CHECK(aac_test_active_transforms() == 0);
        CHECK(aac_test_active_samples() == 0);
        CHECK(aac_test_active_buffers() == 0);
    }
    // R16: runtime HRESULT failures in ProcessOutput/ProcessInput keep the Runtime category.
    {
        DecoderContext co;
        std::string err;
        CHECK(co.configure(cfg, 128, 48000, 0, &err));
        std::vector<int16_t> pcm;
        int64_t start = 0;
        bool got = false;
        CHECK(co.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 0, 1024,
                           static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
        aac_test_set_process_output_failure(static_cast<int64_t>(E_OUTOFMEMORY));
        pcm.clear(); start = 0; got = false;
        CHECK(!co.decode_au(f.aus[1].data(), static_cast<uint32_t>(f.aus[1].size()), 1024, 1024,
                            static_cast<uint32_t>(f.rate), 1024, pcm, &start, &got));
        CHECK(co.error_kind() == DecoderErrorKind::Runtime);
        CHECK(co.error().find("ProcessOutput failed") != std::string::npos);
        aac_test_reset_hooks();
    }
    {
        DecoderContext ci;
        std::string err;
        CHECK(ci.configure(cfg, 128, 48000, 0, &err));
        aac_test_set_process_input_failure(static_cast<int64_t>(MF_E_SHUTDOWN));
        std::vector<int16_t> pcm;
        int64_t start = 0;
        bool got = false;
        CHECK(!ci.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 0, 1024,
                            static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
        CHECK(ci.error_kind() == DecoderErrorKind::Runtime);
        CHECK(ci.error().find("ProcessInput failed") != std::string::npos);
        aac_test_reset_hooks();
    }
    // R10: decoder grid consistency rejects wrong timestamp/duration/source-grid combinations.
    {
        DecoderContext cg;
        std::string err;
        CHECK(cg.configure(cfg, 128, 48000, 0, &err));
        std::vector<int16_t> pcm;
        int64_t start = 0;
        bool got = false;
        CHECK(!cg.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 512, 512,
                            static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
        CHECK(cg.error_kind() == DecoderErrorKind::Invalid);
        cg.reset();
        CHECK(!cg.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 1024, 1024,
                            static_cast<uint32_t>(f.rate), 0, pcm, &start, &got));
        CHECK(cg.error_kind() == DecoderErrorKind::Invalid);
        cg.reset();
        CHECK(!cg.decode_au(f.aus[0].data(), static_cast<uint32_t>(f.aus[0].size()), 0, 1024,
                            static_cast<uint32_t>(f.rate), 10231, pcm, &start, &got));
        CHECK(cg.error_kind() == DecoderErrorKind::Invalid);
    }
    aac_test_reset_hooks();
    }
    CHECK(aac_test_lease_count() == 0);
    CHECK(aac_test_com_count() == 0);
    CHECK(aac_test_mf_module_loaded() == 0);
    CHECK(aac_test_active_transforms() == 0);
    CHECK(aac_test_active_samples() == 0);
    CHECK(aac_test_active_buffers() == 0);
}
#else
static void test_aac_mf_protocol() { report_skip_or_fail_suite("M2 MF protocol gate (non-Windows)"); }
#endif

static uint64_t rd_be64v(const std::vector<uint8_t>& b, size_t off) {
    return (static_cast<uint64_t>(rd_be32(b, off)) << 32) | rd_be32(b, off + 4);
}

static std::vector<std::pair<int64_t, int64_t>> top_level_boxes(const std::vector<uint8_t>& b, const char* type) {
    std::vector<std::pair<int64_t, int64_t>> out;
    int64_t pos = 0;
    const int64_t L = static_cast<int64_t>(b.size());
    while (pos + 8 <= L) {
        const uint32_t s32 = rd_be32(b, static_cast<size_t>(pos));
        int64_t hdr = 8;
        int64_t sz = s32;
        if (s32 == 1) {
            if (pos + 16 > L) break;
            const uint64_t s64 = rd_be64v(b, static_cast<size_t>(pos) + 8);
            if (s64 > static_cast<uint64_t>(INT64_MAX)) break;
            hdr = 16;
            sz = static_cast<int64_t>(s64);
        } else if (s32 == 0) {
            sz = L - pos;
        }
        if (sz < hdr || pos + sz > L) break;
        if (std::memcmp(b.data() + pos + 4, type, 4) == 0) out.push_back({pos, pos + sz});
        pos += sz;
    }
    return out;
}

static void test_w3a_fix2_parser() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = parser_fixture();  // 60 AUs
    // H-A: initial and backward sidx seeks must use hint_locate_tick and not fetch preceding moof headers.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.fragment_count = 6;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        auto moofs = top_level_boxes(bytes, "moof");
        CHECK(moofs.size() == 6);
        AccessUnit au;
        Need nd;
        for (int phase = 0; phase < 2; ++phase) {
            ByteStore store(static_cast<int64_t>(bytes.size()));
            Mp4Index idx;
            bool hole = true;
            // Prime the parsed header first so the log measures locate() only (not header top-level scan).
            RangeLog parse_log;
            ReadResult r = drive_mp4(
                store, bytes, [&](Need& nn) { return idx.parse(store, nn); }, 5000, 0, &parse_log, &hole);
            CHECK(r == ReadResult::Ready && hole);
            RangeLog log;
            const int64_t target_frame = phase == 0 ? 36 * 1024 + 7 : 12 * 1024 + 9;
            hole = true;
            if (phase == 0) {
                r = drive_mp4(
                    store, bytes, [&](Need& nn) { return idx.locate(store, target_frame, au, nn); }, 5000, 0,
                    &log, &hole);
                CHECK(r == ReadResult::Ready && hole);
            } else {
                // Prime fragment 3 first, then seek backward into STILL-UNCACHED fragment 1 on same index.
                r = drive_mp4(
                    store, bytes, [&](Need& nn) { return idx.locate(store, 36 * 1024 + 2, au, nn); }, 5000, 0,
                    nullptr, &hole);
                CHECK(r == ReadResult::Ready && hole);
                hole = true;
                r = drive_mp4(
                    store, bytes, [&](Need& nn) { return idx.locate(store, target_frame, au, nn); }, 5000, 0,
                    &log, &hole);
                CHECK(r == ReadResult::Ready && hole);
                // R24: fragment 1 was still uncached after priming fragment 3; assert its body was requested.
                bool body_requested = false;
                for (const auto& rg : log.ranges) {
                    if ((rg.first < moofs[1].second && rg.second > moofs[1].first) ||
                        intersects_any(ranges, rg.first, rg.second)) {
                        body_requested = true;
                        break;
                    }
                }
                CHECK(body_requested);
            }
            const int target_frag = phase == 0 ? 3 : 1;
            CHECK(au.offset == ranges[static_cast<size_t>(phase == 0 ? 36 : 12)].first);
            // H1: physical top-level header verification may read preceding moof headers/body to prove the
            // first fragment, but no preceding fragment mdat/AU payload may be fetched by the hint path.
            const int aus_per_frag = static_cast<int>(ranges.size() / moofs.size());
            for (const auto& rg : log.ranges) {
                for (int i = 0; i < target_frag * aus_per_frag && i < static_cast<int>(ranges.size()); ++i) {
                    CHECK(!(rg.first < ranges[static_cast<size_t>(i)].second &&
                            rg.second > ranges[static_cast<size_t>(i)].first));
                }
            }
        }
    }
    // H-B: nonzero first tfdt=2048 with matching elst media_time=2048; locate_media_tick(0) clamps to first AU
    // and EOF-before-first also clamps to FIRST (not last), while beyond-last clamps to last.
    {
        AacFixture tf = f;
        tf.trim_delay_ticks = 2048;
        tf.presentation_frames = tf.total_decode_frames - 2048 - 333;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = true;
        o.tfdt_bias = 2048;
        o.fragment_count = 3;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(tf, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need nd;
        CHECK(idx.parse(store, nd) == ReadResult::Ready);
        CHECK(idx.validate_all(store, nd) == ReadResult::Ready);
        AccessUnit au;
        CHECK(idx.locate_media_tick(store, 0, au, nd) == ReadResult::Ready);
        CHECK(au.offset == ranges.front().first);
        CHECK(idx.locate_media_tick(store, static_cast<int64_t>(1) << 50, au, nd) == ReadResult::Ready);
        if (au.offset != ranges.back().first) {
            int found_idx = -1;
            for (int i = 0; i < static_cast<int>(ranges.size()); ++i) {
                if (ranges[static_cast<size_t>(i)].first == au.offset) { found_idx = i; break; }
            }
            std::printf("  H-B EOF clamp got=%lld idx=%d expected=%lld lastidx=%zu\n", (long long)au.offset,
                        found_idx, (long long)ranges.back().first, ranges.size() - 1);
        }
        CHECK(au.offset == ranges.back().first);
    }
    // H-C scenario 1: a free box between fragments plus a nonzero timeline gap must be rejected by next() and
    // first_missing().
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.fragment_count = 3;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        auto moofs = top_level_boxes(bytes, "moof");
        CHECK(moofs.size() == 3);
        size_t tfdt_pos = 0;
        bool found = false;
        for (int64_t i = moofs[1].first; i + 16 <= moofs[1].second; ++i) {
            if (std::memcmp(bytes.data() + i, "tfdt", 4) == 0) {
                tfdt_pos = static_cast<size_t>(i);
                found = true;
                break;
            }
        }
        CHECK(found);
        if (found) {
            const uint64_t v = rd_be64v(bytes, tfdt_pos + 8);
            wr_be64(bytes, tfdt_pos + 8, v + 10240);
        }
        const int64_t insert_at = moofs[1].first;
        std::vector<uint8_t> freeb(24, 0);
        wr_be32(freeb, 0, 24);
        std::memcpy(freeb.data() + 4, "free", 4);
        std::vector<uint8_t> gapbytes;
        gapbytes.reserve(bytes.size() + freeb.size());
        gapbytes.insert(gapbytes.end(), bytes.begin(), bytes.begin() + insert_at);
        gapbytes.insert(gapbytes.end(), freeb.begin(), freeb.end());
        gapbytes.insert(gapbytes.end(), bytes.begin() + insert_at, bytes.end());
        ByteStore store(static_cast<int64_t>(gapbytes.size()));
        store.write(0, gapbytes.data(), gapbytes.size());
        Mp4Index idx;
        Need nd;
        CHECK(idx.parse(store, nd) == ReadResult::Ready);
        AccessUnit au;
        CHECK(idx.locate(store, 0, au, nd) == ReadResult::Ready);
        AccessUnit nx;
        ReadResult last = ReadResult::Ready;
        // Fragment 0 has 20 AUs (60 / 3); consuming all 20 reaches the gapped successor.
        for (int i = 0; i < 20; ++i) last = idx.next(store, nx, nd);
        CHECK(last == ReadResult::Invalid);
        // first_missing also propagates the terminal gap.
        Mp4Index idx2;
        Need nd2;
        CHECK(idx2.parse(store, nd2) == ReadResult::Ready);
        int64_t ma = -1, mb = -1;
        CHECK(idx2.first_missing(store, 0, fixture_frames48(f), &ma, &mb, nd2) == ReadResult::Invalid);
    }
    // H-C scenario 2: next() after validate_all with an invalid cursor must yield the first AU, not End.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.fragment_count = 6;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need nd;
        CHECK(idx.parse(store, nd) == ReadResult::Ready);
        CHECK(idx.validate_all(store, nd) == ReadResult::Ready);
        AccessUnit au;
        CHECK(idx.next(store, au, nd) == ReadResult::Ready);
        CHECK(au.offset == ranges[0].first);
    }
    // H-D: evicted no-tfdt fragment is reloaded correctly under LRU pressure (small test budget).
    {
        AacFixture big = synthetic_fixture(48000, 2, 240);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.fragment_count = 2;
        o.omit_tfdt_after_first = true;
        o.implicit_default_samples = true;
        o.implicit_default_explicit_offset = true;
        o.trex_default_size = static_cast<uint32_t>(big.aus[0].size());
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(big, o, &ranges);
        mp4_test_set_index_budget(4096);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need nd;
        ReadResult r = idx.parse(store, nd);
        CHECK(r == ReadResult::Ready);
        AccessUnit au;
        r = idx.locate(store, 150 * 1024 + 5, au, nd);
        CHECK(r == ReadResult::Ready);
        if (r == ReadResult::Ready) CHECK(au.offset == ranges[150].first);
        AccessUnit au0;
        CHECK(idx.locate(store, 10 * 1024 + 5, au0, nd) == ReadResult::Ready);
        CHECK(au0.offset == ranges[10].first);
        // Fragment 1 (no tfdt) samples were evicted by LRU; reload must still resolve from stored dts_begin.
        AccessUnit auAgain;
        r = idx.locate(store, 160 * 1024 + 7, auAgain, nd);
        if (r != ReadResult::Ready) std::printf("  H-D reload failed r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        if (r == ReadResult::Ready) CHECK(auAgain.offset == ranges[160].first);
        mp4_test_set_index_budget(16ll << 20);
    }
    // H-E/R24: trun with count=1,000,000 and valid nonzero default size (AU > maxLen) must be rejected
    // before allocating the sample array; the reserve counter stays zero and the result is Unsupported.
    {
        AacFixture sp = f;
        for (auto& au : sp.aus) au.resize(256, 0);  // > maxLen 64, parser-only spike fixture
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.trun_spike = true;
        o.trex_default_size = 256;
        auto bytes = build_mp4(sp, o);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need nd;
        ReadResult r = idx.parse(store, nd);
        CHECK(r == ReadResult::Ready);
        mp4_test_reset_counters();
        r = idx.validate_all(store, nd);
        if (r != ReadResult::Unsupported) {
            std::printf("  trun spike r=%d err=%s\n", (int)r, idx.last_error().c_str());
        }
        CHECK(r == ReadResult::Unsupported);
        CHECK(mp4_test_last_trun_reserve_bytes() == 0);
    }
    // H-E: compact progressive map supports the full 1,000,000 AU / >3.5 h ceiling within 16 MiB.
    {
        AacFixture huge;
        huge.rate = 48000;
        huge.channels = 2;
        huge.asc = f.asc;
        const int count = 1000000;
        huge.aus.assign(static_cast<size_t>(count), f.aus[0]);
        huge.total_decode_frames = static_cast<int64_t>(count) * 1024;
        huge.presentation_frames = huge.total_decode_frames - 500;
        huge.trim_delay_ticks = 0;
        Mp4Options o;
        o.constant_stsz = true;
        auto bytes = build_mp4(huge, o);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need nd;
        ReadResult r = idx.parse(store, nd);
        if (r != ReadResult::Ready) std::printf("  progressive 1M parse r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        CHECK(idx.au_count() == count);
        AccessUnit au;
        CHECK(idx.locate(store, static_cast<int64_t>(count) * 1024 - 10000, au, nd) == ReadResult::Ready);
        int64_t a = 0, b = 0;
        CHECK(idx.au_byte_span(store, 0, 100000, &a, &b) && b > a);
    }
    // M-G: first_missing/au_byte_span starting at output frame 0 include pre-trim AUs.
    {
        AacFixture tf = f;
        tf.trim_delay_ticks = 2112;
        tf.presentation_frames = tf.total_decode_frames - 2112 - 333;
        Mp4Options o;
        o.use_elst = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(tf, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        store.forget(ranges[0].first, ranges[0].second);
        Mp4Index idx;
        Need nd;
        CHECK(idx.parse(store, nd) == ReadResult::Ready);
        int64_t ma = -1, mb = -1;
        CHECK(idx.first_missing(store, 0, 960, &ma, &mb, nd) == ReadResult::Ready);
        if (ma != ranges[0].first) std::printf("  M-G first_missing got=%lld expected=%lld\n", (long long)ma,
                                               (long long)ranges[0].first);
        CHECK(ma == ranges[0].first);
        int64_t a = 0, b = 0;
        CHECK(idx.au_byte_span(store, 0, 960, &a, &b));
        CHECK(a == ranges[0].first);
    }
    // H-E/M-F: >48 MiB sparse pre-ready tail-moov stream cannot grow resident bytes past 48 MiB.
    {
        Mp4Options o;
        o.tail_moov = true;
        o.co64 = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto orig = build_mp4(f, o, &ranges);
        const int64_t ftyp_end = static_cast<int64_t>(rd_be32(orig, 0));
        CHECK(ftyp_end > 8 && ftyp_end < 64);
        const int64_t pad_per = 256 * 1024;
        const int box_count = 200;  // 50 MiB of free boxes, one header page each
        const int64_t padding = pad_per * box_count;
        std::vector<uint8_t> big;
        big.reserve(orig.size() + static_cast<size_t>(padding));
        big.insert(big.end(), orig.begin(), orig.begin() + ftyp_end);
        for (int i = 0; i < box_count; ++i) {
            const size_t at = big.size();
            big.resize(at + static_cast<size_t>(pad_per), 0);
            wr_be32(big, at, static_cast<uint32_t>(pad_per));
            std::memcpy(big.data() + at + 4, "free", 4);
        }
        big.insert(big.end(), orig.begin() + ftyp_end, orig.end());
        // Patch every co64 entry in the shifted tail moov by +padding.
        size_t co64 = std::string::npos;
        for (size_t i = static_cast<size_t>(ftyp_end + padding); i + 12 <= big.size(); ++i) {
            if (std::memcmp(big.data() + i, "co64", 4) == 0) { co64 = i; break; }
        }
        CHECK(co64 != std::string::npos);
        if (co64 != std::string::npos) {
            const uint32_t entries = rd_be32(big, co64 + 8);
            for (uint32_t i = 0; i < entries; ++i) {
                const size_t eoff = co64 + 12 + static_cast<size_t>(i) * 8;
                wr_be64(big, eoff, rd_be64v(big, eoff) + static_cast<uint64_t>(padding));
            }
        }
        auto sh = std::make_shared<Shared>();
        Track t(95, sh, static_cast<int64_t>(big.size()), 0, true);
        int64_t fed = 0;
        int steps = 0;
        for (; steps < 5000; ++steps) {
            xc_track_info ti{};
            t.info(&ti);
            if (ti.header_ready) break;
            if (ti.error != 0) break;
            int64_t from = 0, to = 0;
            if (!t.next_fetch(64 * 1024, &from, &to)) break;
            CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(big.size()) && to - from <= 64 * 1024);
            if (!(from >= 0 && to > from)) break;
            CHECK(t.feed(from, big.data() + from, static_cast<size_t>(to - from)) == XC_OK);
            fed += to - from;
            xc_track_info ti2{};
            t.info(&ti2);
            CHECK(ti2.bytes_resident <= (48ll << 20));
        }
        xc_track_info ti{};
        t.info(&ti);
        std::printf("  sparse >48MiB pre-ready: header=%d err=%d resident=%lld fed=%lld steps=%d\n", (int)ti.header_ready,
                    (int)ti.error, (long long)ti.bytes_resident, (long long)fed, steps);
        CHECK(ti.header_ready && ti.error == 0);
        CHECK(ti.bytes_resident <= (48ll << 20));
        CHECK(ti.bytes_resident < 40ll * 1024 * 1024);  // proves eviction actually dropped earlier header pages
        CHECK(steps < 5000);
    }
}

static void test_mp4_fragment_integrity() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = parser_fixture();
    const int n = static_cast<int>(f.aus.size());
    CHECK(n == 60);
    // H4: no-sidx A->B->C, validate_all->locate(0), C->A, first_missing interleaved with next.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.fragment_count = 6;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need nd;
        CHECK(idx.parse(store, nd) == ReadResult::Ready);
        CHECK(idx.validate_all(store, nd) == ReadResult::Ready);
        AccessUnit au;
        CHECK(idx.locate(store, 0, au, nd) == ReadResult::Ready);
        CHECK(au.offset == ranges[0].first);
        // Sequential playback spans fragment A into B and C.
        for (int i = 1; i <= 21; ++i) {
            AccessUnit nx;
            CHECK(idx.next(store, nx, nd) == ReadResult::Ready);
            CHECK(nx.offset == ranges[i].first);
        }
        // C -> A after validate_all.
        int64_t target_frame = static_cast<int64_t>(n - 3) * 1024 + 17;
        if (target_frame >= fixture_frames48(f)) target_frame = fixture_frames48(f) - 1;
        CHECK(idx.locate(store, target_frame, au, nd) == ReadResult::Ready);
        const int exp_last = static_cast<int>(target_frame / 1024);
        CHECK(au.offset == ranges[exp_last].first);
        CHECK(idx.locate(store, 0, au, nd) == ReadResult::Ready);
        CHECK(au.offset == ranges[0].first);
        // first_missing does not move the next() cursor.
        CHECK(idx.locate(store, 30 * 1024 + 100, au, nd) == ReadResult::Ready);
        CHECK(au.offset == ranges[30].first);
        int64_t miss_a = -1, miss_b = -1;
        CHECK(idx.first_missing(store, 0, fixture_frames48(f), &miss_a, &miss_b, nd) == ReadResult::Ready);
        CHECK(miss_a == -1 && miss_b == -1);
        AccessUnit after;
        CHECK(idx.next(store, after, nd) == ReadResult::Ready);
        CHECK(after.offset == ranges[31].first);
        // first_missing still reports the located cursor's next after allocating missing ranges via next().
        idx.validate_all(store, nd);
        CHECK(idx.locate(store, 40 * 1024 + 9, au, nd) == ReadResult::Ready);
        CHECK(au.offset == ranges[40].first);
        const int saved_off = static_cast<int>(au.offset);
        CHECK(saved_off == ranges[40].first);
    }
    // H5: grouped sidx reference (one ref covering all moofs), partial sidx hides tail, and v1 sidx with
    // nonzero first_offset after a leading free box. sidx is only a hint; validate_all proves full coverage.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.sidx_grouped = true;
        o.fragment_count = 6;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        bool hole_ok = true;
        RangeLog log;
        ReadResult r = drive_mp4(store, bytes, [&](Need& nn) { return idx.parse(store, nn); }, 5000, 0, &log, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        const int target_au = 36;
        AccessUnit au;
        Need nd;
        log = RangeLog{};
        hole_ok = true;
        r = drive_mp4(
            store, bytes,
            [&](Need& nn) { return idx.locate(store, static_cast<int64_t>(target_au) * 1024 + 7, au, nn); }, 5000, 0,
            &log, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        CHECK(au.offset == ranges[target_au].first);
        for (const auto& rg : log.ranges) CHECK(!intersects_any(ranges, rg.first, rg.second));
        bool vh = true;
        CHECK(drive_mp4(store, bytes, [&](Need& nn) { return idx.validate_all(store, nn); }, 10000, 0, nullptr, &vh) ==
              ReadResult::Ready);
        CHECK(vh);
        CHECK(idx.info().presentation_frames48 == f.presentation_frames);
    }
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.sidx_partial = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        bool hole_ok = true;
        RangeLog log;
        ReadResult r = drive_mp4(store, bytes, [&](Need& nn) { return idx.parse(store, nn); }, 5000, 0, &log, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        const int target_au = 45;
        AccessUnit au;
        Need nd;
        hole_ok = true;
        r = drive_mp4(
            store, bytes,
            [&](Need& nn) { return idx.locate(store, static_cast<int64_t>(target_au) * 1024 + 3, au, nn); }, 10000, 0,
            nullptr, &hole_ok);
        CHECK(r == ReadResult::Ready && hole_ok);
        CHECK(au.offset == ranges[target_au].first);
        bool vh2 = true;
        CHECK(drive_mp4(store, bytes, [&](Need& nn) { return idx.validate_all(store, nn); }, 10000, 0, nullptr, &vh2) ==
              ReadResult::Ready);
        CHECK(vh2);
    }
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.sidx_v1 = true;
        o.sidx_leading_free = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need nd;
        CHECK(idx.parse(store, nd) == ReadResult::Ready);
        AccessUnit au;
        CHECK(idx.locate(store, 32 * 1024 + 5, au, nd) == ReadResult::Ready);
        CHECK(au.offset == ranges[32].first);
        CHECK(idx.validate_all(store, nd) == ReadResult::Ready);
    }
    // M6/H6: explicit tfhd base_data_offset with a negative trun data_offset is accepted and resolves to the
    // mdat payload.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.explicit_base_offset = true;
        o.explicit_base_negative = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        store.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need nd;
        CHECK(idx.parse(store, nd) == ReadResult::Ready);
        AccessUnit au;
        CHECK(idx.locate(store, 30 * 1024, au, nd) == ReadResult::Ready);
        CHECK(au.offset == ranges[30].first);
        CHECK(idx.validate_all(store, nd) == ReadResult::Ready);
    }
    // M3: malformed later moof with no active decoder must surface as a Track error during read-ahead instead
    // of looking idle forever.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.fragment_count = 6;
        o.use_elst = false;
        auto bytes = build_mp4(f, o);
        const size_t trun_pos = [&]() {
            size_t best = std::string::npos;
            const char pat[4] = {'t', 'r', 'u', 'n'};
            for (size_t i = 0; i + 4 <= bytes.size(); ++i) {
                if (std::memcmp(bytes.data() + i, pat, 4) == 0) best = i;
            }
            return best;
        }();
        CHECK(trun_pos != std::string::npos && trun_pos >= 4);
        if (trun_pos != std::string::npos && trun_pos >= 4) {
            // Corrupt the last trun box size to < 8 (malformed child box inside the last moof).
            wr_be32(bytes, trun_pos - 4, 4);
            auto sh = std::make_shared<Shared>();
            Track t(80, sh, static_cast<int64_t>(bytes.size()), 0, true);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.header_ready && ti.error == 0);
            t.set_role_position_and_bump(t.op_role(), 0);
            for (int i = 0; i < 100; ++i) {
                int64_t from = 0, to = 0;
                if (!t.next_fetch(128 * 1024, &from, &to)) break;
                if (t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) != XC_OK) break;
            }
            t.info(&ti);
            if (ti.error != XC_ERR_FORMAT) {
                std::printf("  M3 later-moof error=%d header=%d\n", (int)ti.error, (int)ti.header_ready);
            }
            // R29: demux/map Invalid/Unsupported are format failures in both fetch and decode paths.
            CHECK(ti.error == XC_ERR_FORMAT);
        }
    }
}

static void test_mp4_sparse_co64() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = parser_fixture();
    Mp4Options o;
    o.co64 = true;
    o.stsc_grouped = true;
    std::vector<std::pair<int64_t, int64_t>> ranges;
    auto bytes = build_mp4(f, o, &ranges);
    CHECK(bytes.size() > 500 && ranges.size() == f.aus.size());
    size_t co64 = std::string::npos;
    for (size_t i = 0; i + 4 <= bytes.size(); ++i) {
        if (std::memcmp(bytes.data() + i, "co64", 4) == 0) { co64 = i; break; }
    }
    CHECK(co64 != std::string::npos);
    if (co64 == std::string::npos) return;
    const uint32_t chunks = rd_be32(bytes, co64 + 8);
    CHECK(chunks > 0);
    const int64_t old_payload = ranges.front().first;
    const int64_t mdat_hdr = old_payload - 8;
    const int64_t payload_len = ranges.back().second - old_payload;
    const int64_t high_mdat = (4ll << 30) + (1ll << 20);
    const int64_t high_payload = high_mdat + 8;
    const int64_t delta = high_payload - old_payload;
    CHECK(mdat_hdr > 0);
    std::vector<uint8_t> patched(bytes.begin(), bytes.begin() + mdat_hdr);
    for (uint32_t i = 0; i < chunks; ++i) {
        const size_t eoff = co64 + 12 + static_cast<size_t>(i) * 8;
        const uint64_t oldv = (static_cast<uint64_t>(rd_be32(patched, eoff)) << 32) | rd_be32(patched, eoff + 4);
        CHECK(oldv >= static_cast<uint64_t>(old_payload));
        wr_be64(patched, eoff, oldv + static_cast<uint64_t>(delta));
    }
    const int64_t total_len = high_payload + payload_len;
    CHECK(total_len > (4ll << 30) && total_len < (8ll << 30));
    ByteStore store(total_len);
    store.write(0, patched.data(), patched.size());
    const int64_t gap = high_mdat - mdat_hdr;
    CHECK(gap > 0);
    std::vector<uint8_t> free_hdr;
    if (gap <= 0xFFFFFFFFll) {
        free_hdr.resize(8);
        wr_be32(free_hdr, 0, static_cast<uint32_t>(gap));
        std::memcpy(free_hdr.data() + 4, "free", 4);
    } else {
        free_hdr.resize(16);
        wr_be32(free_hdr, 0, 1);
        std::memcpy(free_hdr.data() + 4, "free", 4);
        wr_be64(free_hdr, 8, static_cast<uint64_t>(gap));
    }
    store.write(mdat_hdr, free_hdr.data(), free_hdr.size());
    std::vector<uint8_t> mdat_hdr_bytes(8);
    wr_be32(mdat_hdr_bytes, 0, static_cast<uint32_t>(8 + payload_len));
    std::memcpy(mdat_hdr_bytes.data() + 4, "mdat", 4);
    store.write(high_mdat, mdat_hdr_bytes.data(), mdat_hdr_bytes.size());
    Mp4Index idx;
    Need nd;
    ReadResult r = idx.parse(store, nd);
    if (r != ReadResult::Ready) std::printf("  co64 sparse parse r=%d err=%s\n", (int)r, idx.last_error().c_str());
    CHECK(r == ReadResult::Ready);
    AccessUnit au;
    CHECK(idx.locate(store, 12345, au, nd) == ReadResult::Ready);
    const int exp = static_cast<int>(12345 / 1024);
    CHECK(au.offset == high_payload + (ranges[exp].first - old_payload));
    CHECK(au.offset > (4ll << 30));
    CHECK(store.resident() < 512 * 1024);
    std::printf("  sparse co64 length=%lld resident=%lld bytes locate=%lld\n", (long long)store.length(),
                (long long)store.resident(), (long long)au.offset);
}

#if defined(_WIN32)
static bool probe_write_file(const std::wstring& path, const std::vector<uint8_t>& data) {
    HANDLE h = CreateFileW(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return false;
    size_t off = 0;
    bool ok = true;
    while (off < data.size()) {
        DWORD chunk = static_cast<DWORD>(std::min<size_t>(data.size() - off, 1u << 20));
        DWORD written = 0;
        if (!WriteFile(h, data.data() + off, chunk, &written, nullptr) || written != chunk) { ok = false; break; }
        off += written;
    }
    if (!CloseHandle(h)) ok = false;
    return ok;
}

static bool probe_remove_file(const std::wstring& path) {
    return DeleteFileW(path.c_str()) != 0;
}

static int run_hidden_cmd(const std::wstring& cmdline) {
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi{};
    std::vector<wchar_t> buf(cmdline.begin(), cmdline.end());
    buf.push_back(0);
    if (!CreateProcessW(nullptr, buf.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi)) {
        return -1;
    }
    WaitForSingleObject(pi.hProcess, 30000);
    DWORD code = 1;
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return static_cast<int>(code);
}

// Hosted Windows runners expose TEMP through an 8.3 short spelling (for example C:\Users\RUNNER~1\...).
// The cached probe/reader must canonicalize that spelling to the long path instead of rejecting valid files.
static void test_cached_probe_short_path_aliases() {
    using namespace xc;
    using namespace testmedia;
    wchar_t tmp[MAX_PATH];
    const DWORD tn = GetTempPathW(MAX_PATH, tmp);
    CHECK(tn > 0 && tn < MAX_PATH);
    if (tn == 0 || tn >= MAX_PATH) return;
    const std::wstring root = std::wstring(tmp, tn) + L"xmusic-short-" + std::to_wstring(GetCurrentProcessId());
    const bool made = CreateDirectoryW(root.c_str(), nullptr) != 0;
    const DWORD err = made ? 0 : GetLastError();
    CHECK(made || err == ERROR_ALREADY_EXISTS);
    if (!made && err != ERROR_ALREADY_EXISTS) return;
    const std::wstring file = root + L"\\tone-短.webm";
    const auto bytes = probe_webm(false, false, false);
    CHECK(probe_write_file(file, bytes));
    std::vector<std::wstring> spellings{file};
    std::vector<wchar_t> short_buf(32768, 0);
    const DWORD sn = GetShortPathNameW(file.c_str(), short_buf.data(), static_cast<DWORD>(short_buf.size()));
    if (sn > 0 && sn < short_buf.size()) {
        std::wstring short_file(short_buf.data(), sn);
        if (short_file != file) spellings.push_back(short_file);
    }
    for (const auto& p : spellings) {
        LocalReader reader;
        CHECK(reader.open_private(p.c_str(), static_cast<int64_t>(bytes.size())) == LocalStatus::Ok);
        xc_media_probe out{};
        CHECK(xc_probe_cached_audio(p.c_str(), static_cast<int64_t>(bytes.size()), &out) == kProbeOk);
        CHECK(out.kind == kDecoderWebmOpus && out.rate == 48000 && out.channels == 2 && out.frames48 == 2880);
        const std::wstring missing = p.substr(0, p.find_last_of(L'\\') + 1) + L"missing-short-probe.webm";
        xc_media_probe absent{};
        CHECK(xc_probe_cached_audio(missing.c_str(), 16, &absent) == kProbeIo);
    }
    DeleteFileW(file.c_str());
    RemoveDirectoryW(root.c_str());
}

static bool test_same_path_ci(const std::wstring& a, const std::wstring& b) {
    return a.size() == b.size() &&
           CompareStringOrdinal(a.c_str(), static_cast<int>(a.size()), b.c_str(), static_cast<int>(b.size()),
                                TRUE) == CSTR_EQUAL;
}

struct ProbePathRaceHookState {
    // ancestor replacement attempt
    bool ancestor_check = false;
    std::wstring parent_dir;
    DWORD delete_open_err = 0;
    DWORD move_err = 0;
    bool delete_open_blocked = false;
    bool move_blocked = false;
    // alias reassignment attempt
    bool alias_check = false;
    std::wstring alias_short;
    std::wstring alias_orig;
    std::wstring alias_renamed;
    std::wstring alias_short_now;
    const std::vector<uint8_t>* alias_bytes = nullptr;
    bool alias_moved = false;
    bool alias_reassigned = false;
    bool alias_replaced = false;
};

static void probe_path_race_hook(int point, void* ctx) {
    auto* s = static_cast<ProbePathRaceHookState*>(ctx);
    if (!s) return;
    if (point == xc::kProbePathHookParentChainOpen && !s->ancestor_check && !s->parent_dir.empty()) {
        s->ancestor_check = true;
        // A second open requesting DELETE must fail with a sharing violation while our directory handle is held.
        HANDLE h = CreateFileW(s->parent_dir.c_str(), DELETE,
                               FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr, OPEN_EXISTING,
                               FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
        if (h == INVALID_HANDLE_VALUE) {
            s->delete_open_err = GetLastError();
            s->delete_open_blocked = true;
        } else {
            CloseHandle(h);
        }
        const std::wstring moved = s->parent_dir + L"-moved";
        if (MoveFileExW(s->parent_dir.c_str(), moved.c_str(), 0)) {
            MoveFileExW(moved.c_str(), s->parent_dir.c_str(), 0);
        } else {
            s->move_err = GetLastError();
            s->move_blocked = true;
        }
    } else if (point == xc::kProbePathHookLeafBeforeOpen && !s->alias_check && !s->alias_short.empty()) {
        s->alias_check = true;
        // Reassign the short alias: move the original file to a new long name (its 8.3 alias follows it)
        // and recreate a decoy at the canonical long path resolved before this hook. The old implementation
        // opened the pre-resolved long path (decoy) and compared final path to itself, accepting it; opening
        // the requested short spelling now lands on the moved file whose identity disagrees with the
        // canonical entry resolved for the requested alias.
        if (MoveFileExW(s->alias_orig.c_str(), s->alias_renamed.c_str(), 0)) {
            s->alias_moved = true;
            wchar_t lb[32768] = {};
            const DWORD n = GetLongPathNameW(s->alias_short.c_str(), lb, static_cast<DWORD>((sizeof(lb) / sizeof(lb[0]))));
            if (n > 0 && n < (sizeof(lb) / sizeof(lb[0]))) {
                s->alias_short_now.assign(lb, n);
                s->alias_reassigned = test_same_path_ci(s->alias_short_now, s->alias_renamed);
            }
            if (s->alias_bytes) s->alias_replaced = localtest::write_bytes(s->alias_orig, *s->alias_bytes);
        }
    }
}

// H8: deterministic directory-chain replacement and leaf short-alias reassignment tests for both
// cached probing (xc_probe_cached_audio) and LocalReader's private open (probe_open_private_readonly).
static void test_cached_probe_path_race_hooks() {
    using namespace xc;
    using namespace testmedia;
    localtest::TempDir tmp;
    CHECK(tmp.ok);
    if (!tmp.ok) return;
    wchar_t cb[32768] = {};
    const DWORD cn = GetLongPathNameW(tmp.path.c_str(), cb, static_cast<DWORD>((sizeof(cb) / sizeof(cb[0]))));
    CHECK(cn > 0 && cn < (sizeof(cb) / sizeof(cb[0])));
    if (cn == 0 || cn >= (sizeof(cb) / sizeof(cb[0]))) return;
    const std::wstring root_long(cb, cn);
    const auto valid = probe_webm(false, false, false);

    // 1) Ancestor replacement: both entry points keep a share-protected handle chain; a concurrent
    // DELETE open and directory rename must fail with sharing violations.
    {
        const std::wstring chain_dir = root_long + L"\\chaindir";
        CHECK(CreateDirectoryW(chain_dir.c_str(), nullptr) != 0);
        const std::wstring file = chain_dir + L"\\tone-短.webm";
        CHECK(probe_write_file(file, valid));
        ProbePathRaceHookState s;
        s.parent_dir = chain_dir;
        probe_test_set_path_hook(&probe_path_race_hook, &s);
        xc_media_probe out{};
        const int rc = xc_probe_cached_audio(file.c_str(), static_cast<int64_t>(valid.size()), &out);
        probe_test_set_path_hook(nullptr, nullptr);
        CHECK(s.ancestor_check);
        CHECK(s.delete_open_blocked && s.delete_open_err == ERROR_SHARING_VIOLATION);
        CHECK(s.move_blocked && s.move_err == ERROR_SHARING_VIOLATION);
        CHECK(rc == kProbeOk && out.kind == kDecoderWebmOpus);
        ProbePathRaceHookState s2;
        s2.parent_dir = chain_dir;
        probe_test_set_path_hook(&probe_path_race_hook, &s2);
        LocalReader reader;
        const LocalStatus lrc = reader.open_private(file.c_str(), static_cast<int64_t>(valid.size()));
        probe_test_set_path_hook(nullptr, nullptr);
        CHECK(s2.ancestor_check);
        CHECK(s2.delete_open_blocked && s2.delete_open_err == ERROR_SHARING_VIOLATION);
        CHECK(s2.move_blocked && s2.move_err == ERROR_SHARING_VIOLATION);
        CHECK(lrc == LocalStatus::Ok);
        reader.close();
        DeleteFileW(file.c_str());
        CHECK(RemoveDirectoryW(chain_dir.c_str()) != 0);
    }
    // 2) Alias reassignment between canonical resolution and leaf open must be rejected by both paths.
    for (int entry = 0; entry < 2; ++entry) {
        const std::wstring alias_dir = root_long + L"\\aliasdir" + (entry == 0 ? L"a" : L"b");
        CHECK(CreateDirectoryW(alias_dir.c_str(), nullptr) != 0);
        const std::wstring orig = alias_dir + L"\\alias-long-target-file.webm";
        const std::wstring renamed = alias_dir + L"\\renamed-long-target-file.webm";
        CHECK(probe_write_file(orig, valid));
        wchar_t sb[32768] = {};
        const DWORD sn = GetShortPathNameW(orig.c_str(), sb, static_cast<DWORD>((sizeof(sb) / sizeof(sb[0]))));
        CHECK(sn > 0 && sn < (sizeof(sb) / sizeof(sb[0])));
        if (sn == 0 || sn >= (sizeof(sb) / sizeof(sb[0]))) continue;
        const std::wstring short_path(sb, sn);
        if (test_same_path_ci(short_path, orig)) {
            sub_check_skip_allowed("8.3 short alias generation for H8 race test");
            DeleteFileW(orig.c_str());
            RemoveDirectoryW(alias_dir.c_str());
            continue;
        }
        ProbePathRaceHookState s;
        s.alias_short = short_path;
        s.alias_orig = orig;
        s.alias_renamed = renamed;
        s.alias_bytes = &valid;
        probe_test_set_path_hook(&probe_path_race_hook, &s);
        if (entry == 0) {
            xc_media_probe out{};
            const int rc = xc_probe_cached_audio(short_path.c_str(), static_cast<int64_t>(valid.size()), &out);
            probe_test_set_path_hook(nullptr, nullptr);
            if (rc != kProbeInvalid) {
                std::printf("  H8 alias cached probe rc=%d moved=%d reassigned=%d\n", rc, s.alias_moved ? 1 : 0,
                            s.alias_reassigned ? 1 : 0);
            }
            CHECK(rc == kProbeInvalid && out.kind == 0);
        } else {
            LocalReader reader;
            const LocalStatus lrc = reader.open_private(short_path.c_str(), static_cast<int64_t>(valid.size()));
            probe_test_set_path_hook(nullptr, nullptr);
            CHECK(lrc == LocalStatus::Invalid);
        }
        CHECK(s.alias_check && s.alias_moved && s.alias_reassigned && s.alias_replaced);
        DeleteFileW(orig.c_str());
        DeleteFileW(renamed.c_str());
        DeleteFileW(short_path.c_str());
        RemoveDirectoryW(alias_dir.c_str());
    }
}

static void test_media_probe_native() {
    using namespace xc;
    using namespace testmedia;
    wchar_t tmp[MAX_PATH];
    DWORD tn = GetTempPathW(MAX_PATH, tmp);
    CHECK(tn > 0 && tn < MAX_PATH);
    if (tn == 0 || tn >= MAX_PATH) return;
    std::wstring root = std::wstring(tmp, tn);
    root += L"xmusic-w3a-probe-";
    root += std::to_wstring(GetCurrentProcessId());
    root += L"-测试";
    bool made_dir = CreateDirectoryW(root.c_str(), nullptr) != 0;
    if (!made_dir && GetLastError() == ERROR_ALREADY_EXISTS) made_dir = true;
    CHECK(made_dir);
    if (!made_dir) return;
    auto path = [&](const wchar_t* name) { return root + L"\\" + name; };
    auto probe = [&](const std::wstring& p, int64_t expect) {
        xc_media_probe out{};
        out.kind = 7;
        const int rc = xc_probe_cached_audio(p.c_str(), expect, &out);
        if (rc != 0) CHECK(out.kind == 0 && out.rate == 0 && out.channels == 0 && out.frames48 == 0);
        return std::make_pair(rc, out);
    };
    std::vector<std::wstring> cleanup_files;
    std::vector<std::wstring> cleanup_dirs;
    // H14 WebM endpoints: valid, video+Opus (unsupported), independently damaged first/last packet.
    {
        auto valid = probe_webm(false, false, false);
        auto bad_first = probe_webm(false, true, false);
        auto bad_last = probe_webm(false, false, true);
        auto video = probe_webm(true, false, false);
        auto p_valid = path(L"valid.webm");
        auto p_corrupt = path(L"corrupt.webm");
        auto p_video = path(L"video.webm");
        CHECK(probe_write_file(p_valid, valid));
        CHECK(probe_write_file(p_corrupt, bad_last));
        CHECK(probe_write_file(p_video, video));
        cleanup_files.push_back(p_valid);
        cleanup_files.push_back(p_corrupt);
        cleanup_files.push_back(p_video);
        auto r = probe(p_valid, static_cast<int64_t>(valid.size()));
        CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus && r.second.rate == 48000 &&
              r.second.channels == 2 && r.second.frames48 == 2880);
        if (r.first != kProbeOk) std::printf("  valid webm probe rc=%d kind=%d\n", r.first, r.second.kind);
        r = probe(p_corrupt, static_cast<int64_t>(bad_last.size()));
        CHECK(r.first == kProbeInvalid && r.second.kind == 0);
        if (r.first != kProbeInvalid) std::printf("  corrupt-last webm probe rc=%d\n", r.first);
        r = probe(p_video, static_cast<int64_t>(video.size()));
        CHECK(r.first == kProbeUnsupported && r.second.kind == 0);
        if (r.first != kProbeUnsupported) std::printf("  video webm probe rc=%d\n", r.first);
        // Also damage only the first endpoint.
        auto p_cf = path(L"corrupt_first.webm");
        CHECK(probe_write_file(p_cf, bad_first));
        cleanup_files.push_back(p_cf);
        r = probe(p_cf, static_cast<int64_t>(bad_first.size()));
        CHECK(r.first == kProbeInvalid && r.second.kind == 0);
        // M-E: no-cues WebM with trailing Void/Tags and first block split across two clusters is valid.
        auto nc = probe_webm(false, false, false, true, false);
        auto nc_split = probe_webm(false, false, false, true, true);
        auto pnc = path(L"no-cues-trailing.webm");
        auto pncs = path(L"split-clusters.webm");
        CHECK(probe_write_file(pnc, nc));
        CHECK(probe_write_file(pncs, nc_split));
        cleanup_files.push_back(pnc);
        cleanup_files.push_back(pncs);
        r = probe(pnc, static_cast<int64_t>(nc.size()));
        if (r.first != kProbeOk) std::printf("  no-cues trailing webm probe rc=%d\n", r.first);
        CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus);
        r = probe(pncs, static_cast<int64_t>(nc_split.size()));
        if (r.first != kProbeOk) std::printf("  split-cluster webm probe rc=%d\n", r.first);
        CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus);
        // R20 endpoints: damaged A + healthy B, sparse cues + damaged physical tail, valid sub-960 clip.
        auto bad_a = probe_webm_extra(3);
        auto sparse = probe_webm_extra(4);
        auto sub960 = probe_webm_extra(5);
        auto silent = probe_webm_extra(2);
        auto p_bad_a = path(L"damaged-a-healthy-b.webm");
        auto p_sparse = path(L"sparse-cues-damaged-tail.webm");
        auto p_sub960 = path(L"sub960.webm");
        auto p_silent = path(L"silent.webm");
        CHECK(probe_write_file(p_bad_a, bad_a));
        CHECK(probe_write_file(p_sparse, sparse));
        CHECK(probe_write_file(p_sub960, sub960));
        CHECK(probe_write_file(p_silent, silent));
        cleanup_files.push_back(p_bad_a);
        cleanup_files.push_back(p_sparse);
        cleanup_files.push_back(p_sub960);
        cleanup_files.push_back(p_silent);
        r = probe(p_bad_a, static_cast<int64_t>(bad_a.size()));
        if (r.first == kProbeOk) std::printf("  damaged-A healthy-B webm accepted\n");
        CHECK(r.first == kProbeInvalid && r.second.kind == 0);
        r = probe(p_sparse, static_cast<int64_t>(sparse.size()));
        if (r.first == kProbeOk) std::printf("  sparse-cues damaged-tail webm accepted\n");
        CHECK(r.first == kProbeInvalid && r.second.kind == 0);
        r = probe(p_sub960, static_cast<int64_t>(sub960.size()));
        if (r.first != kProbeOk) std::printf("  sub960 webm probe rc=%d\n", r.first);
        CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus && r.second.frames48 == 960);
        r = probe(p_silent, static_cast<int64_t>(silent.size()));
        if (r.first != kProbeOk) std::printf("  silent webm probe rc=%d\n", r.first);
        CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus);
    }
    // R18: root-aware parent splitter (C:\song.webm -> C:\, never drive-relative C:).
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    {
        wchar_t out[64] = {};
        CHECK(probe_test_parent_dir(L"C:\\song.webm", out, 64));
        CHECK(std::wstring(out) == L"C:\\");
        CHECK(probe_test_parent_dir(L"C:\\dir\\song.webm", out, 64));
        CHECK(std::wstring(out) == L"C:\\dir");
        CHECK(!probe_test_parent_dir(L"C:\\", out, 64));
        CHECK(!probe_test_parent_dir(L"C:", out, 64));
    }
#endif
    // H16 path forms rejected BEFORE filesystem access: UNC/device/relative/traversal/reserved device name.
    {
        xc_media_probe out{};
        CHECK(xc_probe_cached_audio(L"\\\\server\\share\\file.webm", 100, &out) == kProbeInvalid && out.kind == 0);
        CHECK(xc_probe_cached_audio(L"\\\\?\\C:\\Windows\\win.ini", 100, &out) == kProbeInvalid && out.kind == 0);
        CHECK(xc_probe_cached_audio(L"C:\\foo\\..\\bar.webm", 100, &out) == kProbeInvalid && out.kind == 0);
        CHECK(xc_probe_cached_audio(L"C:\\foo\\NUL", 100, &out) == kProbeInvalid && out.kind == 0);
        CHECK(xc_probe_cached_audio(L"C:\\foo\\CON.txt", 100, &out) == kProbeInvalid && out.kind == 0);
        CHECK(xc_probe_cached_audio(L"relative.webm", 16, &out) == kProbeInvalid && out.kind == 0);
        CHECK(xc_probe_cached_audio(nullptr, 16, &out) == kProbeInvalid);
        auto missing = path(L"missing.webm");
        CHECK(xc_probe_cached_audio(missing.c_str(), 16, &out) == kProbeIo && out.kind == 0);
        // Directory path is not a regular private file.
        CHECK(xc_probe_cached_audio(root.c_str(), 16, &out) != kProbeOk && out.kind == 0);
    }
    // H16 Unicode path + immediate rename after success and failure.
    {
        auto valid = probe_webm(false, false, false);
        auto p = path(L"创建-音.webm");
        CHECK(probe_write_file(p, valid));
        cleanup_files.push_back(p);
        auto r = probe(p, static_cast<int64_t>(valid.size()));
        CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus);
        auto p2 = path(L"重命名-音.webm");
        CHECK(MoveFileExW(p.c_str(), p2.c_str(), 0) != 0);
        cleanup_files.push_back(p2);
        r = probe(p2, static_cast<int64_t>(valid.size()));
        CHECK(r.first == kProbeOk);
        // Failed probe (wrong size) closes the handle too: immediate rename succeeds.
        xc_media_probe out{};
        CHECK(xc_probe_cached_audio(p2.c_str(), static_cast<int64_t>(valid.size()) + 1, &out) == kProbeInvalid);
        auto p3 = path(L"重命名-失败后.webm");
        CHECK(MoveFileExW(p2.c_str(), p3.c_str(), 0) != 0);
        cleanup_files.push_back(p3);
    }
    // M7: allocation failure at every probe allocation point maps to runtime-missing (3), releases every
    // handle (immediate rename succeeds), and never escapes the C ABI.
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    {
        auto valid = probe_webm(false, false, false);
        auto p = path(L"oom-probe.webm");
        CHECK(probe_write_file(p, valid));
        cleanup_files.push_back(p);
        auto q = path(L"oom-probe-moved.webm");
        int ok_step = -1;
        int oom_steps = 0;
        for (int step = 0; step < 512; ++step) {
            probe_test_set_alloc_fail_step(step);
            xc_media_probe out{};
            const int rc = xc_probe_cached_audio(p.c_str(), static_cast<int64_t>(valid.size()), &out);
            probe_test_set_alloc_fail_step(-1);
            // M7: an allocation failure immediately after opus_decoder_create must destroy the decoder.
            CHECK(probe_test_active_opus_decoders() == 0);
            if (rc == kProbeOk) {
                ok_step = step;
                break;
            }
            ++oom_steps;
            if (rc != kProbeRuntimeMissing || out.kind != 0) {
                std::printf("  M7 alloc step=%d rc=%d kind=%d\n", step, rc, out.kind);
            }
            CHECK(rc == kProbeRuntimeMissing && out.kind == 0);
            CHECK(MoveFileExW(p.c_str(), q.c_str(), 0) != 0);
            CHECK(MoveFileExW(q.c_str(), p.c_str(), 0) != 0);
        }
        probe_test_set_alloc_fail_step(-1);
        CHECK(probe_test_active_opus_decoders() == 0);
        if (ok_step < 0 || oom_steps < 4) std::printf("  M7 ok_step=%d oom_steps=%d\n", ok_step, oom_steps);
        CHECK(ok_step >= 0);
        CHECK(oom_steps >= 4);
    }
#endif
    // H16 reparse parent (directory junction) to an outside target must be rejected without following it.
    {
        auto target = root + L"\\target";
        auto link = root + L"\\link";
        CHECK(CreateDirectoryW(target.c_str(), nullptr) != 0);
        cleanup_dirs.push_back(target);
        auto valid = probe_webm(false, false, false);
        auto inside = target + L"\\inside.webm";
        CHECK(probe_write_file(inside, valid));
        cleanup_files.push_back(inside);
        std::wstring cmd = L"cmd.exe /c mklink /J \"" + link + L"\" \"" + target + L"\"";
        int jr = run_hidden_cmd(cmd);
        if (jr == 0) {
            auto via_link = link + L"\\inside.webm";
            auto r = probe(via_link, static_cast<int64_t>(valid.size()));
            CHECK(r.first == kProbeInvalid && r.second.kind == 0);
            if (r.first != kProbeInvalid) std::printf("  junction probe rc=%d\n", r.first);
            // R17 nested junction above the immediate parent (link\sub\inside.webm): the prefix walk must
            // reject link before ever opening through it.
            auto sub = target + L"\\sub";
            CHECK(CreateDirectoryW(sub.c_str(), nullptr) != 0);
            cleanup_dirs.push_back(sub);
            auto deep = sub + L"\\deep.webm";
            CHECK(probe_write_file(deep, valid));
            cleanup_files.push_back(deep);
            auto via_deep = link + L"\\sub\\deep.webm";
            r = probe(via_deep, static_cast<int64_t>(valid.size()));
            CHECK(r.first == kProbeInvalid && r.second.kind == 0);
            CHECK(RemoveDirectoryW(link.c_str()) != 0);
        } else if (!sub_check_skip_allowed("junction test setup (mklink /J)")) {
            std::printf("  junction skip detail rc=%d\n", jr);
        }
    }
    // M10: hardlink containment is checked with the always-available WebM fixture, independently of MF LC.
    {
        auto valid = probe_webm(false, false, false);
        auto hsl = root + L"\\webm-hardlink-src.webm";
        auto hln = root + L"\\webm-hardlink.webm";
        CHECK(probe_write_file(hsl, valid));
        cleanup_files.push_back(hsl);
        if (CreateHardLinkW(hln.c_str(), hsl.c_str(), nullptr)) {
            cleanup_files.push_back(hln);
            auto r = probe(hln, static_cast<int64_t>(valid.size()));
            CHECK(r.first == kProbeInvalid && r.second.kind == 0);
        } else if (!sub_check_skip_allowed("WebM hardlink probe check (CreateHardLinkW)")) {
            // reduced rig: skip recorded above
        }
    }
    // MP4 probe (real LC): valid, no-sidx, damaged endpoints, unsupported track, classification and STA caller.
    {
        uint32_t mask = xc_decoder_mask();
        RealFixtures& rf = real_fixtures();
        const bool have_lc = (mask & static_cast<uint32_t>(kDecoderMp4Lc)) != 0 && rf.ok;
        if (!have_lc) {
            if (full_rig_required()) {
                CHECK(rf.ok);
                CHECK((mask & static_cast<uint32_t>(kDecoderMp4Lc)) != 0);
            }
            std::printf("SKIP MP4 cached-file probe positive gate (real-LC unavailable)\n");
        } else {
            const AacFixture& f = rf.f48_2;
            std::vector<std::pair<int64_t, int64_t>> ranges;
            auto mp4 = build_mp4(f, Mp4Options{}, &ranges);
            auto p = path(L"tone-音.mp4");
            CHECK(probe_write_file(p, mp4));
            cleanup_files.push_back(p);
            auto r = probe(p, static_cast<int64_t>(mp4.size()));
            CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc && r.second.rate == 48000 &&
                  r.second.channels == 2 && r.second.frames48 == fixture_frames48(f));
            if (r.first != kProbeOk) std::printf("  mp4 probe rc=%d err=%d\n", r.first, r.second.kind);
            // No-sidx fragmented file validates through linear header discovery.
            Mp4Options fo;
            fo.fragmented = true;
            fo.with_sidx = false;
            auto frag = build_mp4(f, fo);
            auto pf = path(L"frag_nosidx-音.mp4");
            CHECK(probe_write_file(pf, frag));
            cleanup_files.push_back(pf);
            r = probe(pf, static_cast<int64_t>(frag.size()));
            CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc &&
                  r.second.frames48 == fixture_frames48(f));
            if (r.first != kProbeOk) std::printf("  mp4 nosidx probe rc=%d\n", r.first);
            // Independently damaged first/last AU endpoints must be rejected as bad media (not accepted).
            for (int which = 0; which < 2; ++which) {
                std::vector<uint8_t> damaged;
                if (which == 0) {
                    damaged = mp4;
                    const auto& rg = ranges.front();
                    for (int64_t i = rg.first; i < rg.second; ++i) damaged[static_cast<size_t>(i)] = 0xFF;
                } else {
                    // Independently damaged tail: corrupt the final AU payload in place, preserving box sizes.
                    damaged = mp4;
                    const auto& rg = ranges.back();
                    for (int64_t i = rg.first; i < rg.second; ++i) damaged[static_cast<size_t>(i)] = 0xFF;
                }
                auto pd = path(which == 0 ? L"damaged_first.mp4" : L"damaged_last.mp4");
                CHECK(probe_write_file(pd, damaged));
                cleanup_files.push_back(pd);
                r = probe(pd, static_cast<int64_t>(damaged.size()));
                if (r.first == kProbeOk) std::printf("  mp4 damaged endpoint %d accepted\n", which);
                CHECK(r.first != kProbeOk && r.second.kind == 0);
            }
            // H-B: nonzero first tfdt=2048 with matching elst media_time=2048 must probe successfully.
            {
                AacFixture tf = f;
                tf.trim_delay_ticks = 2048;
                tf.presentation_frames = tf.total_decode_frames - 2048 - 333;
                Mp4Options ho;
                ho.fragmented = true;
                ho.with_sidx = false;
                ho.use_elst = true;
                ho.tfdt_bias = 2048;
                auto hb = build_mp4(tf, ho);
                auto phb = path(L"nonzero-tfdt-edit.mp4");
                CHECK(probe_write_file(phb, hb));
                cleanup_files.push_back(phb);
                r = probe(phb, static_cast<int64_t>(hb.size()));
                if (r.first != kProbeOk) std::printf("  nonzero tfdt edit probe rc=%d\n", r.first);
                CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc &&
                      r.second.frames48 == fixture_frames48(tf));
            }
            // H2/H6 fix4: multi-mdat fragments and coarse-tick integral AU count probe parity.
            {
                AacFixture two = synthetic_fixture(48000, 2, 2);
                struct P6 {
                    const wchar_t* name;
                    Mp4Options opt;
                    int64_t expect_frames;
                };
                std::vector<P6> variants;
                {
                    P6 v{L"h6-plain-up.mp4", {}, 2048};
                    v.opt.media_timescale = 1000;
                    v.opt.use_elst = false;
                    variants.push_back(v);
                }
                {
                    P6 v{L"h6-plain-down.mp4", {}, 2048};
                    v.opt.media_timescale = 1000;
                    v.opt.use_elst = false;
                    v.opt.stts_fixed_delta = 21;
                    variants.push_back(v);
                }
                {
                    P6 v{L"h6-itun.mp4", {}, 1700};
                    AacFixture tagged = two;
                    tagged.presentation_frames = 1700;
                    v.opt.media_timescale = 1000;
                    v.opt.use_elst = false;
                    v.opt.use_itun = true;
                    auto bytes = build_mp4(tagged, v.opt);
                    auto pp = path(v.name);
                    CHECK(probe_write_file(pp, bytes));
                    cleanup_files.push_back(pp);
                    r = probe(pp, static_cast<int64_t>(bytes.size()));
                    if (r.first != kProbeOk || r.second.frames48 != 1700) {
                        std::printf("  H6 probe itun rc=%d frames=%lld\n", r.first, (long long)r.second.frames48);
                    }
                    CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc && r.second.frames48 == 1700);
                }
                {
                    P6 v{L"h6-frag-up.mp4", {}, 2048};
                    v.opt.fragmented = true;
                    v.opt.with_sidx = false;
                    v.opt.use_elst = false;
                    v.opt.media_timescale = 1000;
                    v.opt.fragment_count = 2;
                    variants.push_back(v);
                }
                {
                    P6 v{L"h6-frag-down.mp4", {}, 2048};
                    v.opt.fragmented = true;
                    v.opt.with_sidx = false;
                    v.opt.use_elst = false;
                    v.opt.media_timescale = 1000;
                    v.opt.fragment_count = 2;
                    v.opt.sample_duration_override = 21;
                    variants.push_back(v);
                }
                for (const P6& v : variants) {
                    auto bytes = build_mp4(two, v.opt);
                    auto pp = path(v.name);
                    CHECK(probe_write_file(pp, bytes));
                    cleanup_files.push_back(pp);
                    r = probe(pp, static_cast<int64_t>(bytes.size()));
                    if (r.first != kProbeOk || r.second.frames48 != v.expect_frames) {
                        std::printf("  H6 probe %ls rc=%d frames=%lld\n", v.name, r.first,
                                    (long long)r.second.frames48);
                    }
                    CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc &&
                          r.second.frames48 == v.expect_frames);
                }
                // H6/H7 probe parity at 44.1 kHz resampling boundaries: plain 10 AUs -> 11146 and a
                // zero-padding deferred tag delay 128 / original 1920 -> 2090.
                {
                    AacFixture pf = synthetic_fixture(44100, 2, 10);
                    Mp4Options po;
                    po.fragmented = true;
                    po.with_sidx = false;
                    po.use_elst = false;
                    po.zero_mvhd_duration = true;
                    po.fragment_count = 2;
                    auto pbytes = build_mp4(pf, po);
                    auto pp = path(L"h6-44-plain.mp4");
                    CHECK(probe_write_file(pp, pbytes));
                    cleanup_files.push_back(pp);
                    r = probe(pp, static_cast<int64_t>(pbytes.size()));
                    if (r.first != kProbeOk || r.second.frames48 != 11146) {
                        std::printf("  H6 probe plain44 rc=%d frames=%lld\n", r.first,
                                    (long long)r.second.frames48);
                    }
                    CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc && r.second.frames48 == 11146);
                }
                {
                    AacFixture tf = synthetic_fixture(44100, 2, 2);
                    tf.trim_delay_ticks = 128;
                    tf.presentation_frames = 1920;  // zero padding: 2048 = 128 + 1920 + 0
                    Mp4Options to;
                    to.fragmented = true;
                    to.with_sidx = false;
                    to.use_elst = false;
                    to.use_itun = true;
                    to.fragment_count = 2;
                    auto tbytes = build_mp4(tf, to);
                    auto tp = path(L"h6-44-tagged.mp4");
                    CHECK(probe_write_file(tp, tbytes));
                    cleanup_files.push_back(tp);
                    r = probe(tp, static_cast<int64_t>(tbytes.size()));
                    if (r.first != kProbeOk || r.second.frames48 != 2090) {
                        std::printf("  H6 probe tagged44 rc=%d frames=%lld\n", r.first,
                                    (long long)r.second.frames48);
                    }
                    CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc && r.second.frames48 == 2090);
                }
                // H2 multi-mdat probe parity.
                AacFixture mm = synthetic_fixture(48000, 2, 8);
                Mp4Options mo;
                mo.fragmented = true;
                mo.with_sidx = false;
                mo.use_elst = false;
                mo.fragment_count = 2;
                mo.multi_mdat = true;
                mo.multi_mdat_gap = 13;
                mo.unreferenced_trailing_mdat = true;
                auto mbytes = build_mp4(mm, mo);
                auto mp = path(L"h2-multimdat.mp4");
                CHECK(probe_write_file(mp, mbytes));
                cleanup_files.push_back(mp);
                r = probe(mp, static_cast<int64_t>(mbytes.size()));
                if (r.first != kProbeOk || r.second.frames48 != 8192) {
                    std::printf("  H2 probe rc=%d frames=%lld\n", r.first, (long long)r.second.frames48);
                }
                CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc && r.second.frames48 == 8192);
            }
            // H2/H12: distant following-mdat headers (>8 MiB and >48 MiB) with moof outside page zero must
            // not cause a sparse refetch cycle in the cached probe (eviction between every fill).
            for (int64_t gap : {9ll * 1024 * 1024, 49ll * 1024 * 1024}) {
                AacFixture gm = synthetic_fixture(48000, 2, 4);
                Mp4Options go;
                go.fragmented = true;
                go.with_sidx = false;
                go.use_elst = false;
                go.fragment_count = 1;
                go.multi_mdat = true;
                go.multi_mdat_gap = gap;
                go.unreferenced_trailing_mdat = true;
                go.leading_fragment_padding = 256 * 1024;
                auto gbytes = build_mp4(gm, go);
                auto gmoofs = top_level_boxes(gbytes, "moof");
                CHECK(gmoofs.size() == 1 && gmoofs[0].first > 256 * 1024);
                auto gp = path(gap > (8ll << 20) && gap < (48ll << 20) ? L"h2-gap-9m.mp4" : L"h2-gap-49m.mp4");
                CHECK(probe_write_file(gp, gbytes));
                cleanup_files.push_back(gp);
                probe_test_reset_stats();
                r = probe(gp, static_cast<int64_t>(gbytes.size()));
                if (r.first != kProbeOk || r.second.frames48 != 4096) {
                    std::printf("  H2 probe gap=%lld rc=%d frames=%lld\n", (long long)gap, r.first,
                                (long long)r.second.frames48);
                }
                CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc && r.second.frames48 == 4096);
                const int64_t peak = probe_test_peak_resident();
                const int64_t ops = probe_test_ops();
                CHECK(peak <= (48ll << 20));
                CHECK(ops < 50000);
            }
            // M-A: hardlink inside staging pointing elsewhere must be rejected (separate source so p's link
            // count remains 1 for later probes).
            {
                auto hard_src = path(L"hardlink-source.mp4");
                auto hard = path(L"hardlink-tone.mp4");
                CHECK(probe_write_file(hard_src, mp4));
                cleanup_files.push_back(hard_src);
                if (CreateHardLinkW(hard.c_str(), hard_src.c_str(), nullptr)) {
                    cleanup_files.push_back(hard);
                    r = probe(hard, static_cast<int64_t>(mp4.size()));
                    CHECK(r.first == kProbeInvalid && r.second.kind == 0);
                } else if (!sub_check_skip_allowed("hardlink probe check (CreateHardLinkW)")) {
                    // reduced rig: skip recorded above
                }
            }
            // Unsupported video track fixture classifies as unsupported (2), not invalid/runtime.
            Mp4Options vo;
            vo.video_track = true;
            auto video_mp4 = build_mp4(f, vo);
            auto pv = path(L"video-track.mp4");
            CHECK(probe_write_file(pv, video_mp4));
            cleanup_files.push_back(pv);
            r = probe(pv, static_cast<int64_t>(video_mp4.size()));
            CHECK(r.first == kProbeUnsupported && r.second.kind == 0);
            // H15: positive mask then factory failure on a valid cached file => runtime missing (3), not corrupt.
            aac_test_set_factory_failure(true);
            r = probe(p, static_cast<int64_t>(mp4.size()));
            CHECK(r.first == kProbeRuntimeMissing && r.second.kind == 0);
            if (r.first != kProbeRuntimeMissing) std::printf("  mp4 factory-fail probe rc=%d\n", r.first);
            aac_test_set_factory_failure(false);
            r = probe(p, static_cast<int64_t>(mp4.size()));
            CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc);
            // R16: runtime HRESULT failure after mask success maps to runtime missing (3) on endpoints too.
            aac_test_set_process_output_failure(static_cast<int64_t>(E_OUTOFMEMORY));
            r = probe(p, static_cast<int64_t>(mp4.size()));
            if (r.first != kProbeRuntimeMissing) std::printf("  R16 probe runtime failure rc=%d\n", r.first);
            CHECK(r.first == kProbeRuntimeMissing && r.second.kind == 0);
            aac_test_set_process_output_failure(0);
            r = probe(p, static_cast<int64_t>(mp4.size()));
            CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc);
            // STA caller apartment: probe owns its MTA verification thread, so both failure and success work.
            for (int fail = 0; fail < 2; ++fail) {
                if (fail) aac_test_set_factory_failure(true);
                int rc = -99;
                xc_media_probe sout{};
                std::thread sta([&] {
                    HRESULT hr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
                    if (FAILED(hr)) { rc = -98; return; }
                    rc = xc_probe_cached_audio(p.c_str(), static_cast<int64_t>(mp4.size()), &sout);
                    CoUninitialize();
                });
                sta.join();
                if (rc == -98) {
                    sub_check_skip_allowed("STA caller check (CoInitializeEx STA)");
                } else {
                    if (fail) CHECK(rc == kProbeRuntimeMissing && sout.kind == 0);
                    else CHECK(rc == kProbeOk && sout.kind == kDecoderMp4Lc);
                }
                if (fail) aac_test_set_factory_failure(false);
            }
            // R4/R24: >48 MiB sparse free-box MP4 probe keeps compressed-store residency under 48 MiB
            // (page 0 + rounded endpoints counted) with a bounded operation count.
            {
                Mp4Options bo;
                bo.tail_moov = true;
                bo.co64 = true;
                auto orig = build_mp4(f, bo);
                const int64_t ftyp_end = static_cast<int64_t>(rd_be32(orig, 0));
                CHECK(ftyp_end > 8 && ftyp_end < 64);
                const int64_t pad_per = 256 * 1024;
                const int box_count = 200;  // 50 MiB of free boxes, one header page each
                const int64_t padding = pad_per * box_count;
                std::vector<uint8_t> big;
                big.reserve(orig.size() + static_cast<size_t>(padding));
                big.insert(big.end(), orig.begin(), orig.begin() + ftyp_end);
                for (int i = 0; i < box_count; ++i) {
                    const size_t at = big.size();
                    big.resize(at + static_cast<size_t>(pad_per), 0);
                    wr_be32(big, at, static_cast<uint32_t>(pad_per));
                    std::memcpy(big.data() + at + 4, "free", 4);
                }
                big.insert(big.end(), orig.begin() + ftyp_end, orig.end());
                size_t co64 = std::string::npos;
                for (size_t i = static_cast<size_t>(ftyp_end + padding); i + 12 <= big.size(); ++i) {
                    if (std::memcmp(big.data() + i, "co64", 4) == 0) { co64 = i; break; }
                }
                CHECK(co64 != std::string::npos);
                if (co64 != std::string::npos) {
                    const uint32_t entries = rd_be32(big, co64 + 8);
                    for (uint32_t i = 0; i < entries; ++i) {
                        const size_t eoff = co64 + 12 + static_cast<size_t>(i) * 8;
                        wr_be64(big, eoff, rd_be64v(big, eoff) + static_cast<uint64_t>(padding));
                    }
                }
                auto pbig = path(L"sparse-big-probe.mp4");
                CHECK(probe_write_file(pbig, big));
                cleanup_files.push_back(pbig);
                mp4_test_set_index_budget(16ll << 20);
                probe_test_reset_stats();
                r = probe(pbig, static_cast<int64_t>(big.size()));
                if (r.first != kProbeOk) std::printf("  sparse big probe rc=%d\n", r.first);
                CHECK(r.first == kProbeOk && r.second.kind == kDecoderMp4Lc);
                CHECK(r.second.frames48 == fixture_frames48(f));
                const int64_t peak = probe_test_peak_resident();
                const int64_t ops = probe_test_ops();
                if (peak > (48ll << 20) || ops >= 50000) {
                    std::printf("  sparse big probe peak=%lld ops=%lld\n", (long long)peak, (long long)ops);
                }
                CHECK(peak <= (48ll << 20));
                CHECK(peak > 0);
                CHECK(ops < 50000);
            }
            // Overlapping file and mask probes.
            {
                std::atomic<int> oks{0};
                std::vector<std::thread> ths;
                for (int i = 0; i < 3; ++i) {
                    ths.emplace_back([&, i] {
                        if (i < 2) {
                            xc_media_probe out{};
                            if (xc_probe_cached_audio(p.c_str(), static_cast<int64_t>(mp4.size()), &out) == kProbeOk &&
                                out.kind == kDecoderMp4Lc) ++oks;
                        } else {
                            uint32_t m = xc_decoder_mask();
                            if (m & static_cast<uint32_t>(kDecoderMp4Lc)) ++oks;
                        }
                    });
                }
                for (auto& th : ths) th.join();
                CHECK(oks.load() == 3);
            }
            CHECK(aac_test_com_count() == 0);
            CHECK(aac_test_lease_count() == 0);
            CHECK(aac_test_mf_module_loaded() == 0);
            CHECK(aac_test_active_transforms() == 0);
            CHECK(aac_test_active_samples() == 0);
            CHECK(aac_test_active_buffers() == 0);
        }
    }
    // Cleanup (subdirectories before their parents).
    for (const auto& f : cleanup_files) probe_remove_file(f);
    for (auto it = cleanup_dirs.rbegin(); it != cleanup_dirs.rend(); ++it) RemoveDirectoryW(it->c_str());
    RemoveDirectoryW(root.c_str());
    CHECK(aac_test_com_count() == 0);
    CHECK(aac_test_lease_count() == 0);
    CHECK(aac_test_mf_module_loaded() == 0);
}
#else
static void test_media_probe_native() { report_skip_or_fail_suite("native cached-file probe tests (non-Windows)"); }
#endif

#if defined(_WIN32)
static void test_w3a_fix4_webm_probe() {
    using namespace xc;
    using namespace testmedia;
    wchar_t tmp[MAX_PATH];
    DWORD tn = GetTempPathW(MAX_PATH, tmp);
    CHECK(tn > 0 && tn < MAX_PATH);
    if (tn == 0 || tn >= MAX_PATH) return;
    std::wstring root = std::wstring(tmp, tn) + L"xmusic-w3a-fix4-probe-" + std::to_wstring(GetCurrentProcessId());
    bool made = CreateDirectoryW(root.c_str(), nullptr) != 0;
    if (!made && GetLastError() == ERROR_ALREADY_EXISTS) made = true;
    CHECK(made);
    if (!made) return;
    auto path = [&](const wchar_t* name) { return root + L"\\" + name; };
    auto probe = [&](const std::wstring& p, int64_t expect) {
        xc_media_probe out{};
        out.kind = 7;
        const int rc = xc_probe_cached_audio(p.c_str(), expect, &out);
        if (rc != 0) CHECK(out.kind == 0 && out.rate == 0 && out.channels == 0 && out.frames48 == 0);
        return std::make_pair(rc, out);
    };
    std::vector<std::wstring> cleanup;
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
    CHECK(enc && err == OPUS_OK);
    std::vector<std::vector<uint8_t>> pk20;
    std::vector<uint8_t> pk10;
    if (enc) {
        std::vector<int16_t> pcm(960 * 2, 0);
        for (int i = 0; i < 4; ++i) {
            for (int s = 0; s < 960; ++s) {
                const double tt = (i * 960 + s) / 48000.0;
                pcm[2 * s] = pcm[2 * s + 1] = static_cast<int16_t>(5000 * std::sin(2 * 3.14159265 * 440.0 * tt));
            }
            uint8_t buf[600];
            int n = opus_encode(enc, pcm.data(), 960, buf, sizeof(buf));
            CHECK(n > 0);
            if (n > 0) pk20.emplace_back(buf, buf + n);
        }
        std::vector<int16_t> pcm10(480 * 2);
        for (int s = 0; s < 480; ++s) pcm10[2 * s] = pcm10[2 * s + 1] = static_cast<int16_t>(4000 * std::sin(0.05 * s));
        uint8_t buf10[400];
        int n10 = opus_encode(enc, pcm10.data(), 480, buf10, sizeof(buf10));
        CHECK(n10 > 0);
        if (n10 > 0) pk10.assign(buf10, buf10 + n10);
        opus_encoder_destroy(enc);
    }
    std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                 0x80, 0xBB, 0, 0, 0, 0, 0};
    auto info = el(0x1549A966u, cat({uint_el(0x2AD7B1u, 1000000, 3), el(0x4489u, {0x42, 0x70, 0, 0})}));
    auto track = el(0xAEu, cat({uint_el(0xD7u, 1, 1), uint_el(0x83u, 2, 1), el(0x86u, {'A', '_', 'O', 'P', 'U', 'S'}),
                                el(0x63A2u, head), uint_el(0x56AAu, 6500000, 4)}));
    auto tracks = el(0x1654AE6Bu, track);
    auto block = [&](int16_t rel, const std::vector<uint8_t>& p) {
        std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
        b.insert(b.end(), p.begin(), p.end());
        return el(0xA3u, b);
    };
    auto cues_for = [&](const std::vector<std::pair<uint64_t, uint64_t>>& pts) {
        std::vector<uint8_t> body;
        for (const auto& pt : pts) {
            body = cat({body, el(0xBBu, cat({uint_el(0xB3u, pt.first, 2),
                el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, pt.second, 4)}))}))});
        }
        return el(0x1C53BB6Bu, body);
    };
    if (pk20.size() == 4 && !pk10.empty()) {
        // H10: truncated trailing SimpleBlock child must fail even though earlier packets are healthy.
        {
            auto cluster_body = cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]), block(20, pk20[1])});
            std::vector<uint8_t> trunc_el;
            put_id(trunc_el, 0xA3u);
            put_size8(trunc_el, 20);  // declares 20 payload bytes
            trunc_el.insert(trunc_el.end(), {0x81, 0, 40, 0x80, 0x01, 0x02, 0x03});  // only 7 supplied
            cluster_body.insert(cluster_body.end(), trunc_el.begin(), trunc_el.end());
            auto cluster = el(0x1F43B675u, cluster_body);
            auto seg = el(0x18538067u, cat({info, tracks, cluster}));
            auto bytes = cat({el(0x1A45DFA3u, {}), seg});
            auto p = path(L"truncated-tail-block.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            CHECK(r.first == kProbeInvalid && r.second.kind == 0);
        }
        // H10: healthy head in cluster A, gap, single healthy 10 ms packet in B that misses part of the
        // final mixer block; old last-cluster-only check accepted, strict backward coverage rejects.
        {
            auto ca = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]), block(20, pk20[1])}));
            auto cb = el(0x1F43B675u, cat({uint_el(0xE7u, 70, 1), block(0, pk10)}));
            auto seg = el(0x18538067u, cat({info, tracks, ca, cb}));
            auto bytes = cat({el(0x1A45DFA3u, {}), seg});
            auto p = path(L"tail-gap.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            CHECK(r.first == kProbeInvalid && r.second.kind == 0);
        }
        // H10: unknown-size cluster with cluster-marker bytes inside a Void payload must use structural
        // boundaries (not a raw payload marker scan).
        {
            std::vector<uint8_t> marker_void = el(0xECu, {0x1F, 0x43, 0xB6, 0x75, 0, 0, 0, 0});
            auto body = cat({uint_el(0xE7u, 0, 1), marker_void, block(0, pk20[0]), block(20, pk20[1]),
                             block(40, pk20[2])});
            std::vector<uint8_t> ucl;
            put_id(ucl, 0x1F43B675u);
            ucl.push_back(0x01);
            for (int i = 0; i < 7; ++i) ucl.push_back(0xFF);  // unknown size
            ucl.insert(ucl.end(), body.begin(), body.end());
            auto seg = el(0x18538067u, cat({info, tracks, ucl}));
            auto bytes = cat({el(0x1A45DFA3u, {}), seg});
            auto p = path(L"unknown-cluster-marker.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            if (r.first != kProbeOk) std::printf("  H10 unknown cluster marker probe rc=%d\n", r.first);
            CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus && r.second.frames48 == 2880);
        }
        // H10: Cues must cover every physical cluster; sparse cues are rejected, complete cues accepted.
        {
            auto ca = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]), block(20, pk20[1])}));
            auto cb = el(0x1F43B675u, cat({uint_el(0xE7u, 40, 1), block(0, pk20[2])}));
            auto sparse = cues_for({{0, 0}});
            uint64_t base_s = info.size() + tracks.size() + sparse.size();
            sparse = cues_for({{0, base_s}});  // only cluster A listed
            auto seg_s = el(0x18538067u, cat({info, tracks, sparse, ca, cb}));
            auto bytes_s = cat({el(0x1A45DFA3u, {}), seg_s});
            auto ps = path(L"sparse-cues-valid-tail.webm");
            CHECK(probe_write_file(ps, bytes_s));
            cleanup.push_back(ps);
            auto rs = probe(ps, static_cast<int64_t>(bytes_s.size()));
            CHECK(rs.first == kProbeInvalid && rs.second.kind == 0);
            auto complete = cues_for({{0, 0}, {40, 0}});
            uint64_t base = info.size() + tracks.size() + complete.size();
            complete = cues_for({{0, base}, {40, base + ca.size()}});
            auto seg_c = el(0x18538067u, cat({info, tracks, complete, ca, cb}));
            auto bytes_c = cat({el(0x1A45DFA3u, {}), seg_c});
            auto pc = path(L"complete-cues.webm");
            CHECK(probe_write_file(pc, bytes_c));
            cleanup.push_back(pc);
            auto rc = probe(pc, static_cast<int64_t>(bytes_c.size()));
            if (rc.first != kProbeOk) std::printf("  H10 complete-cues probe rc=%d\n", rc.first);
            CHECK(rc.first == kProbeOk && rc.second.kind == kDecoderWebmOpus);
        }
        // M8: oversized finite Duration / timecode_scale / cluster timecode are rejected before arithmetic.
        {
            auto ca = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]), block(20, pk20[1]),
                                            block(40, pk20[2])}));
            double huge = 1.0e18;
            uint64_t bits = 0;
            std::memcpy(&bits, &huge, 8);
            std::vector<uint8_t> d8(8);
            for (int i = 0; i < 8; ++i) d8[static_cast<size_t>(i)] = static_cast<uint8_t>(bits >> (56 - 8 * i));
            auto info_huge = el(0x1549A966u, cat({uint_el(0x2AD7B1u, 1000000, 3), el(0x4489u, d8)}));
            auto seg = el(0x18538067u, cat({info_huge, tracks, ca}));
            auto bytes = cat({el(0x1A45DFA3u, {}), seg});
            auto p = path(L"huge-duration.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            CHECK(r.first == kProbeInvalid && r.second.kind == 0);

            auto info_scale = el(0x1549A966u, cat({uint_el(0x2AD7B1u, 1000000000000000000ull, 8),
                                                   el(0x4489u, {0x42, 0x70, 0, 0})}));
            auto seg2 = el(0x18538067u, cat({info_scale, tracks, ca}));
            auto bytes2 = cat({el(0x1A45DFA3u, {}), seg2});
            auto p2 = path(L"huge-scale.webm");
            CHECK(probe_write_file(p2, bytes2));
            cleanup.push_back(p2);
            auto r2 = probe(p2, static_cast<int64_t>(bytes2.size()));
            CHECK(r2.first == kProbeInvalid && r2.second.kind == 0);

            auto ca_big_tc = el(0x1F43B675u, cat({uint_el(0xE7u, 0xFFFFFFFFull, 4), block(0, pk20[0]),
                                                  block(20, pk20[1]), block(40, pk20[2])}));
            auto seg3 = el(0x18538067u, cat({info, tracks, ca_big_tc}));
            auto bytes3 = cat({el(0x1A45DFA3u, {}), seg3});
            auto p3 = path(L"huge-cluster-tc.webm");
            CHECK(probe_write_file(p3, bytes3));
            cleanup.push_back(p3);
            auto r3 = probe(p3, static_cast<int64_t>(bytes3.size()));
            CHECK(r3.first == kProbeInvalid && r3.second.kind == 0);
        }
        // H11: dense cluster with >4096 packets is rejected before expansion, with bounded scratch/decode work.
        {
            std::vector<uint8_t> body = uint_el(0xE7u, 0, 1);
            const auto one_blk = block(0, pk20[0]);
            for (int i = 0; i < 5000; ++i) body.insert(body.end(), one_blk.begin(), one_blk.end());
            const size_t target = 16u * 1024u * 1024u;
            if (body.size() + 64 < target) {
                auto pad = el(0xECu, std::vector<uint8_t>(target - body.size() - 64, 0));
                body.insert(body.end(), pad.begin(), pad.end());
            }
            auto cluster = el(0x1F43B675u, body);
            CHECK(cluster.size() <= 16u * 1024u * 1024u);
            auto seg = el(0x18538067u, cat({info, tracks, cluster}));
            auto bytes = cat({el(0x1A45DFA3u, {}), seg});
            auto p = path(L"dense-cluster.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            probe_test_reset_stats();
            const auto t0 = std::chrono::steady_clock::now();
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                std::chrono::steady_clock::now() - t0).count();
            const int64_t peak = probe_test_peak_resident();
            const int64_t ops = probe_test_ops();
            if (r.first != kProbeInvalid || peak > (20ll << 20) || ops > 200000) {
                std::printf("  H11 dense probe rc=%d peak=%lld ops=%lld ms=%lld\n", r.first, (long long)peak,
                            (long long)ops, (long long)ms);
            }
            CHECK(r.first == kProbeInvalid && r.second.kind == 0);
            CHECK(peak > 0 && peak <= (20ll << 20));
            CHECK(ops < 200000);
            CHECK(ms < 5000);
        }
        // H11: packet-vector capacity is accounted on the parse failure path as well (5000 tiny blocks,
        // no 16 MiB padding).
        {
            std::vector<uint8_t> body = uint_el(0xE7u, 0, 1);
            const auto one_blk = block(0, pk20[0]);
            for (int i = 0; i < 5000; ++i) body.insert(body.end(), one_blk.begin(), one_blk.end());
            auto cluster = el(0x1F43B675u, body);
            auto seg = el(0x18538067u, cat({info, tracks, cluster}));
            auto bytes = cat({el(0x1A45DFA3u, {}), seg});
            auto p = path(L"h11-dense-packet-failure.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            probe_test_reset_stats();
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            const int64_t peak = probe_test_peak_resident();
            if (r.first != kProbeInvalid || peak < static_cast<int64_t>(cluster.size()) + 65536) {
                std::printf("  H11 failure-path probe rc=%d peak=%lld cluster=%zu\n", r.first,
                            (long long)peak, cluster.size());
            }
            CHECK(r.first == kProbeInvalid && r.second.kind == 0);
            CHECK(peak >= static_cast<int64_t>(cluster.size()) + 65536);
            CHECK(peak <= (20ll << 20));
        }
        // H10/M8: effective playback cue validation (ambiguous/duplicate/competing Cues, SeekHead
        // selection, scaled CueTime) plus probe-to-Track acceptance parity.
        {
            auto ca = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]), block(20, pk20[1])}));
            auto cb = el(0x1F43B675u, cat({uint_el(0xE7u, 40, 1), block(0, pk20[2])}));
            auto cp_one = [&](uint64_t t, uint64_t p) {
                return el(0xBBu, cat({uint_el(0xB3u, t, 2),
                                      el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, p, 4)}))}));
            };
            auto cp_two = [&](uint64_t t, uint64_t pa, uint64_t pb) {
                return el(0xBBu, cat({uint_el(0xB3u, t, 2),
                                      el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, pa, 4)})),
                                      el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, pb, 4)}))}));
            };
            auto cues_of = [&](std::vector<std::vector<uint8_t>> pts) {
                std::vector<uint8_t> b;
                for (auto& x : pts) b = cat({b, x});
                return el(0x1C53BB6Bu, b);
            };
            auto track_rejects = [&](const std::vector<uint8_t>& bytes) -> bool {
                auto sh = std::make_shared<xc::Shared>();
                xc::Track tr(700, sh, static_cast<int64_t>(bytes.size()), 0, false);
                const int frc = tr.feed(0, bytes.data(), bytes.size());
                xc_track_info ti{};
                tr.info(&ti);
                return frc != XC_OK || ti.error != 0 || !ti.header_ready;
            };
            auto expect_case = [&](const wchar_t* name, const std::vector<uint8_t>& bytes, bool want_ok) {
                auto p = path(name);
                CHECK(probe_write_file(p, bytes));
                cleanup.push_back(p);
                auto r = probe(p, static_cast<int64_t>(bytes.size()));
                if (want_ok) {
                    if (r.first != kProbeOk) std::printf("  H10 %ls probe rc=%d\n", name, r.first);
                    CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus);
                    CHECK(!track_rejects(bytes));
                } else {
                    if (r.first == kProbeOk) std::printf("  H10 %ls accepted\n", name);
                    CHECK(r.first == kProbeInvalid && r.second.kind == 0);
                    CHECK(track_rejects(bytes));
                }
            };
            // Ambiguous CuePoint with two cluster positions: playback previously indexed only the first.
            {
                std::vector<uint8_t> cues;
                for (int it = 0; it < 3; ++it) {
                    uint64_t base = info.size() + tracks.size() + cues.size();
                    cues = cues_of({cp_two(0, base, base + ca.size())});
                }
                auto seg = el(0x18538067u, cat({info, tracks, cues, ca, cb}));
                expect_case(L"h10-ambiguous-cuepos.webm", cat({el(0x1A45DFA3u, {}), seg}), false);
            }
            // Duplicate cluster position across CuePoints.
            {
                std::vector<uint8_t> cues;
                for (int it = 0; it < 3; ++it) {
                    uint64_t base = info.size() + tracks.size() + cues.size();
                    cues = cues_of({cp_one(0, base), cp_one(40, base)});
                }
                auto seg = el(0x18538067u, cat({info, tracks, cues, ca, cb}));
                expect_case(L"h10-duplicate-cuepos.webm", cat({el(0x1A45DFA3u, {}), seg}), false);
            }
            // Competing Cues elements before the first cluster.
            {
                std::vector<uint8_t> c1, c2;
                for (int it = 0; it < 3; ++it) {
                    uint64_t base = info.size() + tracks.size() + c1.size() + c2.size();
                    c1 = cues_of({cp_one(0, base), cp_one(40, base + ca.size())});
                    c2 = c1;
                }
                auto seg = el(0x18538067u, cat({info, tracks, c1, c2, ca, cb}));
                expect_case(L"h10-competing-cues.webm", cat({el(0x1A45DFA3u, {}), seg}), false);
            }
            // SeekHead selecting a post-cluster Cues element (valid), and a wrong SeekHead target (rejected).
            {
                auto make_seek = [&](uint64_t pos) {
                    auto seek = el(0x4DBBu, cat({el(0x53ABu, {0x1C, 0x53, 0xBB, 0x6B}),
                                                 uint_el(0x53ACu, pos, 4)}));
                    return el(0x114D9B74u, seek);
                };
                auto seekhead = make_seek(0);
                const uint64_t a_rel = seekhead.size() + info.size() + tracks.size();
                const uint64_t b_rel = a_rel + ca.size();
                const uint64_t cues_rel = b_rel + cb.size();
                auto cues = cues_of({cp_one(0, a_rel), cp_one(40, b_rel)});
                CHECK(seekhead.size() + info.size() + tracks.size() + ca.size() + cb.size() == cues_rel);
                seekhead = make_seek(cues_rel);
                auto seg = el(0x18538067u, cat({seekhead, info, tracks, ca, cb, cues}));
                expect_case(L"h10-seekhead-cues.webm", cat({el(0x1A45DFA3u, {}), seg}), true);
                auto bad_seek = make_seek(cues_rel + 1);
                auto seg_bad = el(0x18538067u, cat({bad_seek, info, tracks, ca, cb, cues}));
                expect_case(L"h10-seekhead-wrong.webm", cat({el(0x1A45DFA3u, {}), seg_bad}), false);
                // Two Cues entries in SeekHead are ambiguous.
                auto seek2 = el(0x4DBBu, cat({el(0x53ABu, {0x1C, 0x53, 0xBB, 0x6B}),
                                              uint_el(0x53ACu, cues_rel, 4)}));
                auto dup_seek = el(0x114D9B74u, cat({seek2, seek2}));
                auto seg_dup = el(0x18538067u, cat({dup_seek, info, tracks, ca, cb, cues}));
                expect_case(L"h10-seekhead-dup.webm", cat({el(0x1A45DFA3u, {}), seg_dup}), false);
            }
            // Extreme scaled CueTime (INT64_MAX units with a 1 ms / 2,000,000 ns scale or similar).
            {
                auto info_scale = el(0x1549A966u, cat({uint_el(0x2AD7B1u, 2000000, 3),
                                                       el(0x4489u, {0x42, 0x70, 0, 0})}));
                auto huge_time = [&](uint64_t pos) {
                    std::vector<uint8_t> body;
                    body.push_back(0xB3);
                    put_size8(body, 8);
                    for (int k = 7; k >= 0; --k) body.push_back(static_cast<uint8_t>(0x7FFFFFFFFFFFFFFFull >> (8 * k)));
                    body = cat({body, el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, pos, 4)}))});
                    return el(0xBBu, body);
                };
                std::vector<uint8_t> ch;
                for (int it = 0; it < 3; ++it) {
                    uint64_t b = info_scale.size() + tracks.size() + ch.size();
                    ch = cues_of({huge_time(b)});
                }
                auto seg = el(0x18538067u, cat({info_scale, tracks, ch, ca}));
                expect_case(L"h10-cuetime-extreme.webm", cat({el(0x1A45DFA3u, {}), seg}), false);
            }
            // Fix6: missing, misleading (monotonic but not the physical cluster time), and non-monotonic cues.
            {
                auto cp_nt = [&](uint64_t p) {
                    return el(0xBBu, el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, p, 4)})));
                };
                std::vector<uint8_t> cues;
                for (int it = 0; it < 3; ++it) {
                    uint64_t base = info.size() + tracks.size() + cues.size();
                    cues = cues_of({cp_nt(base), cp_one(40, base + ca.size())});
                }
                auto seg = el(0x18538067u, cat({info, tracks, cues, ca, cb}));
                expect_case(L"h10-cuetime-missing.webm", cat({el(0x1A45DFA3u, {}), seg}), false);
            }
            {
                std::vector<uint8_t> cues;
                for (int it = 0; it < 3; ++it) {
                    uint64_t base = info.size() + tracks.size() + cues.size();
                    cues = cues_of({cp_one(0, base), cp_one(20, base + ca.size())});
                }
                auto seg = el(0x18538067u, cat({info, tracks, cues, ca, cb}));
                expect_case(L"h10-cuetime-misleading.webm", cat({el(0x1A45DFA3u, {}), seg}), false);
            }
            {
                std::vector<uint8_t> cues;
                for (int it = 0; it < 3; ++it) {
                    uint64_t base = info.size() + tracks.size() + cues.size();
                    cues = cues_of({cp_one(40, base), cp_one(0, base + ca.size())});
                }
                auto seg = el(0x18538067u, cat({info, tracks, cues, ca, cb}));
                expect_case(L"h10-cuetime-nonmonotonic.webm", cat({el(0x1A45DFA3u, {}), seg}), false);
            }
        }
        // H11: dense nested/many-cue metadata must be rejected by aggregate cue-entry/metadata budgets before
        // expansion, accounting for cue/cluster scratch on failure paths.
        {
            auto info = el(0x1549A966u, cat({uint_el(0x2AD7B1u, 1000000, 3), el(0x4489u, {0x42, 0x70, 0, 0})}));
            auto head = std::vector<uint8_t>{'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                             0x80, 0xBB, 0, 0, 0, 0, 0};
            auto track = el(0xAEu, cat({uint_el(0xD7u, 1, 1), uint_el(0x83u, 2, 1),
                                        el(0x86u, {'A', '_', 'O', 'P', 'U', 'S'}), el(0x63A2u, head),
                                        uint_el(0x56AAu, 6500000, 4)}));
            auto tracks = el(0x1654AE6Bu, track);
            auto ca = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]), block(20, pk20[1]),
                                           block(40, pk20[2])}));
            // Many syntactically valid CuePoints (4 budget entries each) exceed the aggregate entry budget.
            {
                std::vector<uint8_t> body;
                const int points = 20000;
                body.reserve(static_cast<size_t>(points) * 52);
                for (int i = 0; i < points; ++i) {
                    // Position 0 is in range; duplicate detection/budget must reject before huge insertion.
                    auto pt = el(0xBBu, cat({uint_el(0xB3u, 0, 2),
                                             el(0xB7u, cat({uint_el(0xF7u, 1, 1),
                                                            uint_el(0xF1u, 0, 4)}))}));
                    body.insert(body.end(), pt.begin(), pt.end());
                }
                auto cues = el(0x1C53BB6Bu, body);
                auto seg = el(0x18538067u, cat({info, tracks, cues, ca}));
                auto bytes = cat({el(0x1A45DFA3u, {}), seg});
                auto p = path(L"h11-dense-cuepoints.webm");
                CHECK(probe_write_file(p, bytes));
                cleanup.push_back(p);
                probe_test_reset_stats();
                auto r = probe(p, static_cast<int64_t>(bytes.size()));
                const int64_t peak = probe_test_peak_resident();
                const int64_t ops = probe_test_ops();
                if (r.first != kProbeInvalid || peak > (20ll << 20) || ops > 400000) {
                    std::printf("  H11 dense cues rc=%d peak=%lld ops=%lld\n", r.first, (long long)peak,
                                (long long)ops);
                }
                CHECK(r.first == kProbeInvalid && r.second.kind == 0);
                CHECK(peak > 0 && peak <= (20ll << 20));
                CHECK(ops < 400000);
            }
            // One CuePoint with thousands of nested CueTrackPositions (ambiguous/duplicate): rejected early.
            {
                std::vector<uint8_t> posbody;
                for (int i = 0; i < 2000; ++i) {
                    auto pb = el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, 0, 4)}));
                    posbody.insert(posbody.end(), pb.begin(), pb.end());
                }
                auto cues = el(0x1C53BB6Bu, el(0xBBu, cat({uint_el(0xB3u, 0, 2), posbody})));
                auto seg = el(0x18538067u, cat({info, tracks, cues, ca}));
                auto bytes = cat({el(0x1A45DFA3u, {}), seg});
                auto p = path(L"h11-dense-nested-cuepoint.webm");
                CHECK(probe_write_file(p, bytes));
                cleanup.push_back(p);
                probe_test_reset_stats();
                auto r = probe(p, static_cast<int64_t>(bytes.size()));
                const int64_t peak = probe_test_peak_resident();
                CHECK(r.first == kProbeInvalid && r.second.kind == 0);
                CHECK(peak <= (20ll << 20));
            }
        }
        // Fix6 (M8/H10): negative relative timecode (cluster tc 20 + rel -20 == absolute 0) passes strict probe.
        {
            auto cn = el(0x1F43B675u, cat({uint_el(0xE7u, 20, 1), block(-20, pk20[0]), block(0, pk20[1]),
                                           block(20, pk20[2])}));
            auto seg = el(0x18538067u, cat({info, tracks, cn}));
            auto bytes = cat({el(0x1A45DFA3u, {}), seg});
            auto p = path(L"fix6-negative-rel.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            if (r.first != kProbeOk) std::printf("  fix6 negative-rel probe rc=%d\n", r.first);
            CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus && r.second.frames48 == 2880);
        }
        // Fix6 (H10): no-cue unknown-size cluster A followed by cluster B must be structurally discovered.
        {
            std::vector<uint8_t> ucl;
            put_id(ucl, 0x1F43B675u);
            ucl.push_back(0x01);
            for (int i = 0; i < 7; ++i) ucl.push_back(0xFF);
            auto abody = cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]), block(20, pk20[1])});
            ucl.insert(ucl.end(), abody.begin(), abody.end());
            auto cb = el(0x1F43B675u, cat({uint_el(0xE7u, 40, 1), block(0, pk20[2]), block(20, pk20[3])}));
            auto seg = el(0x18538067u, cat({info, tracks, ucl, cb}));
            auto bytes = cat({el(0x1A45DFA3u, {}), seg});
            auto p = path(L"fix6-unknown-a-b.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            if (r.first != kProbeOk) std::printf("  fix6 unknown A+B probe rc=%d\n", r.first);
            CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus);
        }
        // Fix6 (H11): large cue/physical mismatch must be rejected with complete live scratch accounting.
        {
            auto one_cl = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]),
                                               block(20, pk20[1]), block(40, pk20[2])}));
            std::vector<uint8_t> body;
            const int points = 6000;
            body.reserve(static_cast<size_t>(points) * 70);
            for (int i = 0; i < points; ++i) {
                auto pt = el(0xBBu, cat({uint_el(0xB3u, static_cast<uint64_t>(i), 2),
                                         el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, static_cast<uint64_t>(i), 4)}))}));
                body.insert(body.end(), pt.begin(), pt.end());
            }
            auto cues = el(0x1C53BB6Bu, body);
            auto pad = el(0xECu, std::vector<uint8_t>(50000, 0));
            auto seg = el(0x18538067u, cat({info, tracks, cues, pad, one_cl}));
            auto bytes = cat({el(0x1A45DFA3u, {}), seg});
            auto p = path(L"fix6-large-cue-mismatch.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            probe_test_reset_stats();
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            const int64_t peak = probe_test_peak_resident();
            const int64_t ops = probe_test_ops();
            if (r.first != kProbeInvalid || peak <= 0 || peak > (20ll << 20) || ops > 400000) {
                std::printf("  fix6 large cue mismatch rc=%d peak=%lld ops=%lld\n", r.first, (long long)peak,
                            (long long)ops);
            }
            CHECK(r.first == kProbeInvalid && r.second.kind == 0);
            CHECK(peak > 0 && peak <= (20ll << 20));
            CHECK(ops < 400000);
            // Physical cluster count greatly exceeding the one-cue index must also reject boundedly.
            std::vector<uint8_t> many_clusters;
            for (int i = 0; i < 4000; ++i) {
                auto cl = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0])}));
                many_clusters.insert(many_clusters.end(), cl.begin(), cl.end());
            }
            auto cp = el(0xBBu, cat({uint_el(0xB3u, 0, 2),
                                     el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, 0, 4)}))}));
            auto cues_one = el(0x1C53BB6Bu, cp);
            const uint64_t base = cues_one.size() + info.size() + tracks.size();
            cp = el(0xBBu, cat({uint_el(0xB3u, 0, 2),
                                el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, base, 4)}))}));
            cues_one = el(0x1C53BB6Bu, cp);
            auto seg2 = el(0x18538067u, cat({info, tracks, cues_one, many_clusters}));
            auto bytes2 = cat({el(0x1A45DFA3u, {}), seg2});
            auto p2 = path(L"fix6-many-clusters-one-cue.webm");
            CHECK(probe_write_file(p2, bytes2));
            cleanup.push_back(p2);
            probe_test_reset_stats();
            auto r2 = probe(p2, static_cast<int64_t>(bytes2.size()));
            const int64_t peak2 = probe_test_peak_resident();
            const int64_t ops2 = probe_test_ops();
            if (r2.first != kProbeInvalid || peak2 <= 0 || peak2 > (20ll << 20) || ops2 > 400000) {
                std::printf("  fix6 many-clusters mismatch rc=%d peak=%lld ops=%lld\n", r2.first,
                            (long long)peak2, (long long)ops2);
            }
            CHECK(r2.first == kProbeInvalid && r2.second.kind == 0);
            CHECK(peak2 > 0 && peak2 <= (20ll << 20));
            CHECK(ops2 < 400000);
        }
        // M9: EBML lace integer boundary 0xFF (first size 127 or delta +64), and lacing count 1 rejection.
        {
            int e2 = 0;
            OpusEncoder* oe = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &e2);
            CHECK(oe && e2 == OPUS_OK);
            std::vector<std::vector<uint8_t>> lace_packets;
            if (oe) {
                opus_encoder_ctl(oe, OPUS_SET_BITRATE(8000));
                std::vector<int16_t> pcm(960 * 2, 0);
                for (int i = 0; i < 3; ++i) {
                    uint8_t buf[400];
                    const int n = opus_encode(oe, pcm.data(), 960, buf, sizeof(buf));
                    CHECK(n > 0 && n <= 127);
                    if (n > 0) lace_packets.emplace_back(buf, buf + n);
                }
                opus_encoder_destroy(oe);
            }
            if (lace_packets.size() == 3 && lace_packets[0].size() <= 127 && lace_packets[1].size() <= 191) {
                std::vector<uint8_t> f0 = lace_packets[0];
                f0.resize(127, 0);
                CHECK(opus_packet_pad(f0.data(), static_cast<opus_int32>(lace_packets[0].size()), 127) == OPUS_OK);
                std::vector<uint8_t> f1 = lace_packets[1];
                f1.resize(191, 0);
                CHECK(opus_packet_pad(f1.data(), static_cast<opus_int32>(lace_packets[1].size()), 191) == OPUS_OK);
                std::vector<uint8_t> blk = {0x81, 0, 0, 0x86, 2, 0xFF, 0xFF};
                blk.insert(blk.end(), f0.begin(), f0.end());
                blk.insert(blk.end(), f1.begin(), f1.end());
                blk.insert(blk.end(), lace_packets[2].begin(), lace_packets[2].end());
                auto laced = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), el(0xA3u, blk)}));
                auto info2 = el(0x1549A966u, cat({uint_el(0x2AD7B1u, 1000000, 3),
                                                  el(0x4489u, {0x42, 0x70, 0, 0})}));
                auto head2 = std::vector<uint8_t>{'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                                  0x80, 0xBB, 0, 0, 0, 0, 0};
                auto trk2 = el(0xAEu, cat({uint_el(0xD7u, 1, 1), uint_el(0x83u, 2, 1),
                                           el(0x86u, {'A', '_', 'O', 'P', 'U', 'S'}), el(0x63A2u, head2),
                                           uint_el(0x56AAu, 6500000, 4)}));
                auto trks2 = el(0x1654AE6Bu, trk2);
                auto seg_ok = el(0x18538067u, cat({info2, trks2, laced}));
                auto bytes_ok = cat({el(0x1A45DFA3u, {}), seg_ok});
                auto p_ok = path(L"m9-lace-0xff.webm");
                CHECK(probe_write_file(p_ok, bytes_ok));
                cleanup.push_back(p_ok);
                auto r_ok = probe(p_ok, static_cast<int64_t>(bytes_ok.size()));
                if (r_ok.first != kProbeOk) std::printf("  M9 0xFF lacing probe rc=%d\n", r_ok.first);
                CHECK(r_ok.first == kProbeOk && r_ok.second.kind == kDecoderWebmOpus);

                // Declared lacing count 1 must be rejected.
                std::vector<uint8_t> blk1 = {0x81, 0, 0, 0x86, 0};
                blk1.insert(blk1.end(), lace_packets[0].begin(), lace_packets[0].end());
                auto laced1 = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), el(0xA3u, blk1)}));
                auto seg_bad = el(0x18538067u, cat({info2, trks2, laced1}));
                auto bytes_bad = cat({el(0x1A45DFA3u, {}), seg_bad});
                auto p_bad = path(L"m9-lace-count1.webm");
                CHECK(probe_write_file(p_bad, bytes_bad));
                cleanup.push_back(p_bad);
                auto r_bad = probe(p_bad, static_cast<int64_t>(bytes_bad.size()));
                CHECK(r_bad.first == kProbeInvalid && r_bad.second.kind == 0);
            }
        }
        // M9/fix7 strict-probe agreement: fixed/Xiph/EBML valid lacing, count<2 rejection in every
        // mode, invalid Opus duration rejection, malformed block rejection, and dense 4096-packet cap.
        {
            auto probe_cluster_case = [&](const wchar_t* name, const std::vector<uint8_t>& cluster,
                                          bool want_ok) {
                auto seg = el(0x18538067u, cat({info, tracks, cluster}));
                auto bytes = cat({el(0x1A45DFA3u, {}), seg});
                auto p = path(name);
                CHECK(probe_write_file(p, bytes));
                cleanup.push_back(p);
                probe_test_reset_stats();
                auto r = probe(p, static_cast<int64_t>(bytes.size()));
                const int64_t peak = probe_test_peak_resident();
                if (want_ok) {
                    if (r.first != kProbeOk) std::printf("  M9 %ls probe rc=%d\n", name, r.first);
                    CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus);
                } else {
                    if (r.first != kProbeInvalid) std::printf("  M9 %ls accepted\n", name);
                    CHECK(r.first == kProbeInvalid && r.second.kind == 0);
                }
                CHECK(peak > 0 && peak <= (20ll << 20));
            };
            auto cl = [&](const std::vector<std::vector<uint8_t>>& children) {
                std::vector<uint8_t> body = uint_el(0xE7u, 0, 1);
                for (const auto& c : children) body.insert(body.end(), c.begin(), c.end());
                return el(0x1F43B675u, body);
            };
            auto blk = [&](uint8_t lacing, const std::vector<uint8_t>& after) {
                std::vector<uint8_t> b = {0x81, 0, 0, static_cast<uint8_t>(0x80 | ((lacing & 3) << 1))};
                b.insert(b.end(), after.begin(), after.end());
                return el(0xA3u, b);
            };
            const std::vector<uint8_t> o3 = {0xF8, 0, 0};
            const std::vector<uint8_t> o4 = {0xF8, 0, 0, 0};
            // Fixed {3,3} with valid Opus TOC.
            {
                std::vector<uint8_t> body = {1};
                body.insert(body.end(), o3.begin(), o3.end());
                body.insert(body.end(), o3.begin(), o3.end());
                probe_cluster_case(L"m9-fixed-3-3.webm", cl({blk(2, body)}), true);
            }
            // Xiph {3,4}.
            {
                std::vector<uint8_t> body = {1, 3};
                body.insert(body.end(), o3.begin(), o3.end());
                body.insert(body.end(), o4.begin(), o4.end());
                probe_cluster_case(L"m9-xiph-3-4.webm", cl({blk(1, body)}), true);
            }
            // EBML decreasing delta (-1): sizes {4,3,5}.
            {
                const std::vector<uint8_t> o5 = {0xF8, 0, 0, 0, 0};
                std::vector<uint8_t> body = {2, 0x84, 0xBE};
                body.insert(body.end(), o4.begin(), o4.end());
                body.insert(body.end(), o3.begin(), o3.end());
                body.insert(body.end(), o5.begin(), o5.end());
                probe_cluster_case(L"m9-ebml-decreasing.webm", cl({blk(3, body)}), true);
            }
            // Count 1 rejected in all lacing modes.
            for (uint8_t lacing : {uint8_t(1), uint8_t(2), uint8_t(3)}) {
                std::vector<uint8_t> body = {0};
                body.insert(body.end(), o3.begin(), o3.end());
                const wchar_t* nm = lacing == 1   ? L"m9-count1-xiph.webm"
                                    : lacing == 2 ? L"m9-count1-fixed.webm"
                                                  : L"m9-count1-ebml.webm";
                probe_cluster_case(nm, cl({blk(lacing, body)}), false);
            }
            // Invalid Opus duration and malformed block after valid audio reject the cluster.
            probe_cluster_case(L"m9-invalid-opus.webm",
                               cl({blk(0, {0x77, 0x9B, 0x3F})}), false);
            {
                std::vector<uint8_t> good = {1};
                good.insert(good.end(), o3.begin(), o3.end());
                good.insert(good.end(), o3.begin(), o3.end());
                std::vector<uint8_t> bad = {1, 0xF8, 0, 0, 0xF8, 0};
                probe_cluster_case(L"m9-malformed-after-valid.webm", cl({blk(2, good), blk(2, bad)}),
                                   false);
            }
            // RFC 9559 section 5.1.3.5.7: cross-packet DiscardPadding applies to the complete laced Block
            // in fixed, Xiph and EBML lacing (30 ms trim distributed backwards across three 20 ms packets).
            {
                auto bg_pad = [&](uint8_t lacing, const std::vector<uint8_t>& after, uint64_t pad_ns) {
                    std::vector<uint8_t> b = {0x81, 0, 0,
                                              static_cast<uint8_t>(0x80 | ((lacing & 3) << 1))};
                    b.insert(b.end(), after.begin(), after.end());
                    return el(0xA0u, cat({el(0xA1u, b), uint_el(0x75A2u, pad_ns, 8)}));
                };
                auto bg_laced = [&](uint8_t lacing, const std::vector<uint8_t>& after) {
                    return bg_pad(lacing, after, 30000000ull);
                };
                std::vector<uint8_t> fixed = {2};
                fixed.insert(fixed.end(), o3.begin(), o3.end());
                fixed.insert(fixed.end(), o3.begin(), o3.end());
                fixed.insert(fixed.end(), o3.begin(), o3.end());
                probe_cluster_case(L"fix8-pad-fixed.webm", cl({bg_laced(2, fixed)}), true);
                std::vector<uint8_t> xiph = {2, 3, 4};
                xiph.insert(xiph.end(), o3.begin(), o3.end());
                xiph.insert(xiph.end(), o4.begin(), o4.end());
                xiph.insert(xiph.end(), o3.begin(), o3.end());
                probe_cluster_case(L"fix8-pad-xiph.webm", cl({bg_laced(1, xiph)}), true);
                // EBML equal sizes {3,3,3}: first vint 3, zero signed delta, final derived from payload.
                std::vector<uint8_t> ebml_body = {2, 0x83, 0xBF};
                ebml_body.insert(ebml_body.end(), o3.begin(), o3.end());
                ebml_body.insert(ebml_body.end(), o3.begin(), o3.end());
                ebml_body.insert(ebml_body.end(), o3.begin(), o3.end());
                probe_cluster_case(L"fix8-pad-ebml.webm", cl({bg_laced(3, ebml_body)}), true);
                // M1: cross-packet trim leaving <960 presented frames (fully trimmed trailing packets) must
                // still pass strict probe parity across fixed/Xiph/EBML lacing.
                for (int pi = 0; pi < 2; ++pi) {
                    const uint64_t pad_ns = pi == 0 ? 35000000ull : 40000000ull;
                    probe_cluster_case(pi == 0 ? L"fix9-pad35-fixed.webm" : L"fix9-pad40-fixed.webm",
                                       cl({bg_pad(2, fixed, pad_ns)}), true);
                    probe_cluster_case(pi == 0 ? L"fix9-pad35-xiph.webm" : L"fix9-pad40-xiph.webm",
                                       cl({bg_pad(1, xiph, pad_ns)}), true);
                    probe_cluster_case(pi == 0 ? L"fix9-pad35-ebml.webm" : L"fix9-pad40-ebml.webm",
                                       cl({bg_pad(3, ebml_body, pad_ns)}), true);
                }
                // 4 x 10 ms + 25 ms pad -> 408 presented frames.
                const std::vector<uint8_t> o10 = {0xF0, 0, 0};
                std::vector<uint8_t> fixed10 = {3};
                for (int i = 0; i < 4; ++i) fixed10.insert(fixed10.end(), o10.begin(), o10.end());
                probe_cluster_case(L"fix9-pad25-4x10ms-fixed.webm", cl({bg_pad(2, fixed10, 25000000ull)}), true);
                std::vector<uint8_t> xiph10 = {3, 3, 3, 3};
                for (int i = 0; i < 4; ++i) xiph10.insert(xiph10.end(), o10.begin(), o10.end());
                probe_cluster_case(L"fix9-pad25-4x10ms-xiph.webm", cl({bg_pad(1, xiph10, 25000000ull)}), true);
                std::vector<uint8_t> ebml10 = {3, 0x83, 0xBF, 0xBF};
                for (int i = 0; i < 4; ++i) ebml10.insert(ebml10.end(), o10.begin(), o10.end());
                probe_cluster_case(L"fix9-pad25-4x10ms-ebml.webm", cl({bg_pad(3, ebml10, 25000000ull)}), true);
            }
            // Dense fixed lacing exceeding 4096 packets/cluster rejects boundedly before expansion.
            {
                std::vector<uint8_t> body = {255};
                for (int f = 0; f < 256; ++f) body.insert(body.end(), o3.begin(), o3.end());
                auto one = blk(2, body);
                std::vector<std::vector<uint8_t>> children;
                for (int i = 0; i < 17; ++i) children.push_back(one);
                probe_test_reset_stats();
                probe_cluster_case(L"m9-dense-4096.webm", cl(children), false);
                CHECK(probe_test_ops() < 400000);
            }
        }
        // Fix8 + Low CRC-32: BlockGroup valid global metadata (Void, CRC-32 as unique first child per
        // RFC 8794 section 11.3.1) accepted by strict probe; malformed/late/duplicate CRC and unknown
        // children reject.
        {
            std::vector<uint8_t> bb = {0x81, 0, 40, 0x80};
            bb.insert(bb.end(), pk20[2].begin(), pk20[2].end());
            auto mc = [&](const std::vector<uint8_t>& children) {
                auto cluster = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]),
                                                    block(20, pk20[1]), children}));
                auto seg = el(0x18538067u, cat({info, tracks, cluster}));
                return cat({el(0x1A45DFA3u, {}), seg});
            };
            auto bg_ok = el(0xA0u, cat({el(0xBFu, std::vector<uint8_t>(4, 0x5A)), el(0xA1u, bb),
                                        el(0xECu, std::vector<uint8_t>(5, 0))}));
            auto bytes = mc(bg_ok);
            auto p = path(L"fix8-blockgroup-metadata.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            if (r.first != kProbeOk) std::printf("  Fix8 BlockGroup metadata probe rc=%d\n", r.first);
            CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus);

            auto expect_bad = [&](const wchar_t* name, const std::vector<uint8_t>& b) {
                auto pb = path(name);
                CHECK(probe_write_file(pb, b));
                cleanup.push_back(pb);
                auto rb = probe(pb, static_cast<int64_t>(b.size()));
                CHECK(rb.first == kProbeInvalid && rb.second.kind == 0);
            };
            expect_bad(L"fix8-blockgroup-badcrc.webm",
                       mc(el(0xA0u, cat({el(0xBFu, std::vector<uint8_t>(3, 0)), el(0xA1u, bb)}))));
            expect_bad(L"fix8-blockgroup-latecrc.webm",
                       mc(el(0xA0u, cat({el(0xA1u, bb), el(0xBFu, std::vector<uint8_t>(4, 0x5A))}))));
            expect_bad(L"fix8-blockgroup-dupcrc.webm",
                       mc(el(0xA0u, cat({el(0xBFu, std::vector<uint8_t>(4, 0x5A)),
                                         el(0xBFu, std::vector<uint8_t>(4, 0x5A)), el(0xA1u, bb)}))));
            // Cluster-level CRC-32 placement/uniqueness mirrors playback.
            {
                auto cl_good = el(0x1F43B675u,
                                  cat({el(0xBFu, std::vector<uint8_t>(4, 0x5A)), uint_el(0xE7u, 0, 1),
                                       block(0, pk20[0]), block(20, pk20[1])}));
                auto seg_good = el(0x18538067u, cat({info, tracks, cl_good}));
                auto bg = cat({el(0x1A45DFA3u, {}), seg_good});
                auto pg = path(L"fix8-cluster-crc-first.webm");
                CHECK(probe_write_file(pg, bg));
                cleanup.push_back(pg);
                auto rg = probe(pg, static_cast<int64_t>(bg.size()));
                CHECK(rg.first == kProbeOk && rg.second.kind == kDecoderWebmOpus);
                auto cl_late = el(0x1F43B675u,
                                  cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]), block(20, pk20[1]),
                                       el(0xBFu, std::vector<uint8_t>(4, 0x5A))}));
                auto seg_late = el(0x18538067u, cat({info, tracks, cl_late}));
                expect_bad(L"fix8-cluster-latecrc.webm", cat({el(0x1A45DFA3u, {}), seg_late}));
                auto cdup = el(0x1F43B675u,
                               cat({el(0xBFu, std::vector<uint8_t>(4, 0x5A)),
                                    el(0xBFu, std::vector<uint8_t>(4, 0x5A)), uint_el(0xE7u, 0, 1),
                                    block(0, pk20[0]), block(20, pk20[1])}));
                auto seg_dup = el(0x18538067u, cat({info, tracks, cdup}));
                expect_bad(L"fix8-cluster-dupcrc.webm", cat({el(0x1A45DFA3u, {}), seg_dup}));
            }
            // Low L1: Segment-level CRC-32 first-child/uniqueness/4-byte size and Tracks/TrackEntry CRC-32
            // parity with playback parse_header.
            {
                auto plain_cluster = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0]),
                                                          block(20, pk20[1])}));
                auto mk_seg_file = [&](const std::vector<uint8_t>& seg_body) {
                    return cat({el(0x1A45DFA3u, {}), el(0x18538067u, seg_body)});
                };
                auto crc = [&](size_t n) { return el(0xBFu, std::vector<uint8_t>(n, 0x5A)); };
                auto seg_ok = mk_seg_file(cat({crc(4), info, tracks, plain_cluster}));
                auto po = path(L"fix9-seg-crc-ok.webm");
                CHECK(probe_write_file(po, seg_ok));
                cleanup.push_back(po);
                auto ro = probe(po, static_cast<int64_t>(seg_ok.size()));
                if (ro.first != kProbeOk) std::printf("  L1 seg CRC ok rc=%d\n", ro.first);
                CHECK(ro.first == kProbeOk && ro.second.kind == kDecoderWebmOpus);
                expect_bad(L"fix9-seg-crc-late.webm",
                           mk_seg_file(cat({info, crc(4), tracks, plain_cluster})));
                expect_bad(L"fix9-seg-crc-dup.webm",
                           mk_seg_file(cat({crc(4), crc(4), info, tracks, plain_cluster})));
                expect_bad(L"fix9-seg-crc-3byte.webm",
                           mk_seg_file(cat({crc(3), info, tracks, plain_cluster})));
                expect_bad(L"fix9-seg-crc-postcluster.webm",
                           mk_seg_file(cat({info, tracks, plain_cluster, crc(4)})));
                auto tracks_late_crc = el(0x1654AE6Bu, cat({track, crc(4)}));
                expect_bad(L"fix9-tracks-late-crc.webm",
                           mk_seg_file(cat({info, tracks_late_crc, plain_cluster})));
                auto track_entry_late_crc =
                    el(0xAEu, cat({uint_el(0xD7u, 1, 1), uint_el(0x83u, 2, 1),
                                   el(0x86u, {'A', '_', 'O', 'P', 'U', 'S'}), el(0x63A2u, head),
                                   uint_el(0x56AAu, 6500000, 4), crc(4)}));
                auto tracks_entry_late = el(0x1654AE6Bu, track_entry_late_crc);
                expect_bad(L"fix9-trackentry-late-crc.webm",
                           mk_seg_file(cat({info, tracks_entry_late, plain_cluster})));
                auto tracks_crc_first = el(0x1654AE6Bu, cat({crc(4), track}));
                auto seg_tracks_crc = mk_seg_file(cat({info, tracks_crc_first, plain_cluster}));
                auto pt = path(L"fix9-tracks-first-crc.webm");
                CHECK(probe_write_file(pt, seg_tracks_crc));
                cleanup.push_back(pt);
                auto rt = probe(pt, static_cast<int64_t>(seg_tracks_crc.size()));
                CHECK(rt.first == kProbeOk && rt.second.kind == kDecoderWebmOpus);
            }
        }
        // Finding M2: probe shares the playback direct Cues child limit with mixed Void siblings + CuePoint.
        {
            auto cp = [&](uint64_t pos) {
                return el(0xBBu, cat({uint_el(0xB3u, 0, 2),
                                      el(0xB7u, cat({uint_el(0xF7u, 1, 1), uint_el(0xF1u, pos, 4)}))}));
            };
            auto mk = [&](size_t voids, const wchar_t* name) {
                auto cluster = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), block(0, pk20[0])}));
                std::vector<uint8_t> vb;
                for (size_t i = 0; i < voids; ++i) {
                    auto v = el(0xECu, {});
                    vb.insert(vb.end(), v.begin(), v.end());
                }
                auto cues0 = el(0x1C53BB6Bu, cat({vb, cp(0)}));
                const uint64_t base = cues0.size() + info.size() + tracks.size();
                auto cues = el(0x1C53BB6Bu, cat({vb, cp(base)}));
                auto seg = el(0x18538067u, cat({cues, info, tracks, cluster}));
                auto bytes = cat({el(0x1A45DFA3u, {}), seg});
                auto p = path(name);
                CHECK(probe_write_file(p, bytes));
                cleanup.push_back(p);
                return probe(p, static_cast<int64_t>(bytes.size()));
            };
            auto ra = mk(kWebmMaxCueDirectChildren - 1, L"fix8-cues-mixed-ok.webm");
            if (ra.first != kProbeOk) std::printf("  M2 mixed cues ok rc=%d\n", ra.first);
            CHECK(ra.first == kProbeOk && ra.second.kind == kDecoderWebmOpus);
            auto rr = mk(kWebmMaxCueDirectChildren, L"fix8-cues-mixed-reject.webm");
            CHECK(rr.first == kProbeInvalid && rr.second.kind == 0);
        }
        // L6: missing Info element is accepted with default TimecodeScale (frames48 = 0).
        {
            auto bytes = probe_webm_extra(6);
            auto p = path(L"noinfo.webm");
            CHECK(probe_write_file(p, bytes));
            cleanup.push_back(p);
            auto r = probe(p, static_cast<int64_t>(bytes.size()));
            if (r.first != kProbeOk) std::printf("  L6 noinfo probe rc=%d\n", r.first);
            CHECK(r.first == kProbeOk && r.second.kind == kDecoderWebmOpus && r.second.channels == 2 &&
                  r.second.frames48 == 0);
        }
    }
    for (const auto& f : cleanup) probe_remove_file(f);
    RemoveDirectoryW(root.c_str());
}
#else
static void test_w3a_fix4_webm_probe() {}
#endif

static void test_mf_unavailable() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    using namespace testmedia;
    const uint32_t base_mask = xc_decoder_mask();
    const bool lc_available = (base_mask & static_cast<uint32_t>(kDecoderMp4Lc)) != 0;
    CHECK((base_mask & static_cast<uint32_t>(kDecoderWebmOpus)) != 0);
    CHECK((base_mask & static_cast<uint32_t>(kDecoderMp4He)) == 0);
    // On -> off -> on without any test reset (H1): each explicit capability call verifies fresh MTA state.
    aac_test_set_factory_failure(true);
    {
        // L-A: an engine AAC track that enters a terminal error releases its MFT/MF lease immediately while
        // the engine is still alive.
        {
            const AacFixture& ef = parser_fixture();
            auto emp4 = build_mp4(ef, Mp4Options{});
            xc_engine* eErr = xc_engine_create(48000, 0);
            CHECK(eErr != nullptr);
            if (eErr) {
                xc_track* tErr = xc_track_create(eErr, static_cast<int64_t>(emp4.size()), 0);
                CHECK(tErr != nullptr);
                if (tErr) {
#if defined(_WIN32)
                    CHECK(xc_track_feed(tErr, 0, emp4.data(), emp4.size()) == XC_OK);
                    CHECK(xc_engine_set_track(eErr, tErr, 0) == XC_OK);
                    int err = 0;
                    for (int w = 0; w < 1000; ++w) {
                        xc_track_info ti{};
                        xc_track_info_get(tErr, &ti);
                        err = ti.error;
                        if (err != 0) break;
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    CHECK(err == XC_ERR_STATE);
                    // Worker erases the failed DecoderContext and runs housekeeping; leases/transforms drain.
                    bool drained = false;
                    for (int w = 0; w < 1000; ++w) {
                        if (aac_test_lease_count() == 0 && aac_test_active_transforms() == 0 &&
                            aac_test_active_samples() == 0 && aac_test_active_buffers() == 0) {
                            drained = true;
                            break;
                        }
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    CHECK(drained);
#else
                    // R22: portable public engine tracks disable MP4 routing and reject ISO input as a
                    // WebM/format failure immediately (never reinterpreted as WebM).
                    CHECK(xc_track_feed(tErr, 0, emp4.data(), emp4.size()) == XC_ERR_FORMAT);
                    xc_track_info ti{};
                    xc_track_info_get(tErr, &ti);
                    CHECK(ti.error == XC_ERR_FORMAT && ti.header_ready == 0);
#endif
                }
                xc_engine_destroy(eErr);
                if (tErr) xc_track_release(tErr);
            }
        }
    }
    {
        // W3-G: local WAV/FLAC/MP3/Ogg-Opus (and compiled Vorbis) do not depend on MF and stay advertised;
        // MP4_LC/ADTS_LC/HE must clear while the AAC factory is unavailable.
        auto mf_off_ok = [](uint32_t m) {
            if ((m & static_cast<uint32_t>(kDecoderMp4Lc | kDecoderAdtsLc | kDecoderMp4He)) != 0) return false;
            if ((m & static_cast<uint32_t>(kDecoderWebmOpus)) == 0) return false;
#if defined(_WIN32)
            const uint32_t local = static_cast<uint32_t>(kDecoderWav | kDecoderFlac | kDecoderMp3 | kDecoderOggOpus);
            if ((m & local) != local) return false;
#else
            if (m != static_cast<uint32_t>(kDecoderWebmOpus)) return false;
#endif
            return true;
        };
        uint32_t m = xc_decoder_mask();
        CHECK(mf_off_ok(m));
        // Concurrent calls coalesce on the single in-flight verification and see the same result.
        std::atomic<uint32_t> a{0}, b{0};
        std::thread t1([&] { a.store(xc_decoder_mask()); });
        std::thread t2([&] { b.store(xc_decoder_mask()); });
        t1.join();
        t2.join();
        CHECK(mf_off_ok(a.load()));
        CHECK(mf_off_ok(b.load()));
    }
    // WebM still decodes while the AAC factory is unavailable.
    {
        auto webm = tone_webm();
        auto sh = std::make_shared<Shared>();
        Track t(41, sh, static_cast<int64_t>(webm.size()), 0);
        CHECK(t.feed(0, webm.data(), webm.size()) == XC_OK);
        CHECK(t.ready.load());
        for (int i = 0; i < 400 && t.decode_some(0, 48000 * 3, 50); ++i) {
        }
        CHECK(t.orig.ready_run(0, 48000 * 3) >= 48000 * 3 - 960);
    }
    // AAC header parses from the always-on synthetic fixture, late MFT failure surfaces through TrackInfo.error,
    // leases/COM stay balanced.
    {
        const AacFixture& f = parser_fixture();
        auto mp4 = build_mp4(f, Mp4Options{});
        auto sh = std::make_shared<Shared>();
        Track t(42, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        CHECK(t.ready.load());
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0 && ti.channels == 2);
        {
            xc::MtaThreadScope mta_scope;
            CHECK(mta_scope.ok());
            DecoderContext ctx;
            for (int i = 0; i < 10; ++i) t.decode_some(0, 48000 * 5, 20, &ctx);
        }
        t.info(&ti);
        CHECK(ti.error == XC_ERR_STATE);
        CHECK(aac_test_lease_count() == 0);
        CHECK(aac_test_com_count() == 0);
        CHECK(aac_test_mf_module_loaded() == 0);
        CHECK(aac_test_active_transforms() == 0);
        CHECK(aac_test_active_samples() == 0);
        CHECK(aac_test_active_buffers() == 0);
    }
    aac_test_set_factory_failure(false);
    {
        uint32_t m2 = xc_decoder_mask();
        std::printf("  decoder mask after clearing injected failure: 0x%x (required LC gate %s)\n", m2,
                    lc_available ? "was available" : "SKIPPED");
        CHECK((m2 & static_cast<uint32_t>(kDecoderWebmOpus)) != 0);
        if (lc_available) CHECK((m2 & static_cast<uint32_t>(kDecoderMp4Lc)) != 0);
    }
    // Outer decoder-thread COM initialization failure: latches worker-wide. AAC gets a late typed error while
    // WebM remains usable; failed scope is not counted/uninitialized and nothing leaks.
#if defined(_WIN32)
    aac_test_set_com_failure(true);
    {
        const AacFixture& f = parser_fixture();
        auto mp4 = build_mp4(f, Mp4Options{});
        auto sh = std::make_shared<Shared>();
        Track t(43, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        xc::MtaThreadScope blocked;
        CHECK(!blocked.ok());
        // Null context (failed worker latch) marks the MP4 track late error rather than crashing or stalling.
        t.decode_some(0, 48000, 10, nullptr);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.error == XC_ERR_STATE);
        // Engine worker startup with outer COM failure + WebM decodes on its decoder thread.
        Engine e(48000, 0);
        auto tw = std::make_shared<Track>(e.next_track_id(), e.shared(),
                                          static_cast<int64_t>(tone_webm().size()), 0);
        // Use a fresh WebM vector with stable lifetime.
        std::vector<uint8_t> webm = tone_webm();
        auto tw2 = std::make_shared<Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(webm.size()), 0);
        (void)tw;
        CHECK(tw2->feed(0, webm.data(), webm.size()) == XC_OK);
        e.set_track(tw2, 0);
        e.play(0);
        for (int i = 0; i < 200 && tw2->orig.ready_run(0, 48000 * 2) < 48000 * 2; ++i) {
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
        }
        CHECK(tw2->orig.ready_run(0, 48000 * 2) >= 48000 * 2 - 960);
        e.stop();
        // Engine worker with outer COM failure + AAC track: late typed Track error, no crash/crash-loop.
        {
            xc_engine* eAac = xc_engine_create(48000, 0);
            CHECK(eAac != nullptr);
            if (eAac) {
                xc_track* tAac = xc_track_create(eAac, static_cast<int64_t>(mp4.size()), 0);
                CHECK(tAac != nullptr);
                if (tAac) {
                    CHECK(xc_track_feed(tAac, 0, mp4.data(), mp4.size()) == XC_OK);
                    CHECK(xc_engine_set_track(eAac, tAac, 0) == XC_OK);
                    int err = 0;
                    for (int w = 0; w < 1000; ++w) {
                        xc_track_info ti{};
                        xc_track_info_get(tAac, &ti);
                        err = ti.error;
                        if (err != 0) break;
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    CHECK(err == XC_ERR_STATE);
                }
                xc_engine_destroy(eAac);
                if (tAac) xc_track_release(tAac);
            }
            CHECK(aac_test_com_count() == 0);
            CHECK(aac_test_lease_count() == 0);
            CHECK(aac_test_mf_module_loaded() == 0);
        }
    }
    aac_test_set_com_failure(false);
#endif
    CHECK(aac_test_lease_count() == 0);
    CHECK(aac_test_com_count() == 0);
    CHECK(aac_test_mf_module_loaded() == 0);
    CHECK(aac_test_active_transforms() == 0);
    CHECK(aac_test_active_samples() == 0);
    CHECK(aac_test_active_buffers() == 0);
#endif
}
static void test_resampler_evidence() {
    using namespace xc;
    // Deterministic absolute-grid 24-tap Kaiser-windowed sinc evidence: fractional-origin per-frame kernel,
    // start-position invariance, phase/latency, waveform SNR, CPU and kernel memory.
    AbsolutePcmResampler rs;
    CHECK(rs.configure(44100));
    CHECK(rs.rate() == 44100 && !rs.direct());
    const int src_frames = 44100;
    std::vector<int16_t> src(static_cast<size_t>(src_frames) * 2);
    for (int i = 0; i < src_frames; ++i) {
        const double t = static_cast<double>(i) / 44100.0;
        int16_t v = static_cast<int16_t>(std::lrint(12000.0 * std::sin(2.0 * 3.14159265358979323846 * 1000.0 * t)));
        src[static_cast<size_t>(i) * 2] = v;
        src[static_cast<size_t>(i) * 2 + 1] = v;
    }
    const double origin = 128.5;  // fractional source origin
    std::vector<int16_t> full;
    const int f0 = 1000, fcount = 1500;
    full.resize(static_cast<size_t>(fcount) * 2);
    for (int k = 0; k < fcount; ++k) {
        int16_t pair[2];
        CHECK(rs.frame(f0 + k, origin, src.data(), 0, src_frames, pair));
        full[static_cast<size_t>(k) * 2] = pair[0];
        full[static_cast<size_t>(k) * 2 + 1] = pair[1];
    }
    // Starting from a different supplied decode range must be bit-identical on the absolute grid.
    const int64_t base = 900;
    const int64_t sub_frames = 1200;
    bool bit_identical = true;
    for (int k = 0; k < 120; ++k) {
        int16_t a[2], b[2];
        CHECK(rs.frame(f0 + k, origin, src.data(), 0, src_frames, a));
        CHECK(rs.frame(f0 + k, origin, src.data() + static_cast<size_t>(base) * 2, base, sub_frames, b));
        if (a[0] != b[0] || a[1] != b[1]) bit_identical = false;
    }
    CHECK(bit_identical);
    // Analytic waveform comparison at the exact absolute output positions (fractional origin).
    double sig = 0.0, err = 0.0;
    for (int k = 0; k < fcount; ++k) {
        const int64_t f = f0 + k;
        const double u = origin + static_cast<double>(f) * 44100.0 / 48000.0;
        const double ideal = 12000.0 * std::sin(2.0 * 3.14159265358979323846 * 1000.0 * (u / 44100.0));
        const double got = full[static_cast<size_t>(k) * 2];
        sig += ideal * ideal;
        err += (ideal - got) * (ideal - got);
    }
    const double snr = err > 0 ? 10.0 * std::log10(sig / err) : 999.0;
    std::printf("  resampler 44.1 frac-origin: kernel=%zu bytes waveformSNR=%.1f dB bit-identical=%d\n",
                rs.kernel_bytes(), snr, bit_identical ? 1 : 0);
    CHECK(snr >= 50.0);
    // Impulse position/latency: absolute-grid fractional-origin kernel peaks at the expected output frame.
    std::vector<int16_t> imp_src(static_cast<size_t>(10000) * 2, 0);
    imp_src[5000 * 2] = 20000;
    imp_src[5000 * 2 + 1] = 20000;
    const int64_t expect_imp = static_cast<int64_t>(std::floor((5000.0 - origin) * 48000.0 / 44100.0));
    int best_i = static_cast<int>(expect_imp), best_v = 0;
    for (int64_t f = expect_imp - 4; f <= expect_imp + 4; ++f) {
        int16_t pair[2];
        CHECK(rs.frame(f, origin, imp_src.data(), 0, 10000, pair));
        if (std::abs(static_cast<int>(pair[0])) > best_v) {
            best_v = std::abs(static_cast<int>(pair[0]));
            best_i = static_cast<int>(f);
        }
    }
    CHECK(std::abs(best_i - static_cast<int>(expect_imp)) <= 1 && best_v > 8000);
    // Low L-E: odd coprime rate must not allocate a 48,000-phase table (fallback per-frame kernel).
    {
        AbsolutePcmResampler odd;
        CHECK(odd.configure(47999));
        CHECK(odd.kernel_bytes() == 0);
        int16_t pair[2];
        CHECK(odd.frame(0, 0.0, src.data(), 0, 1000, pair));
    }
    // Direct 48 kHz integer-origin path is an exact copy.
    AbsolutePcmResampler direct;
    CHECK(direct.configure(48000) && direct.direct());
    int16_t pair[2];
    CHECK(direct.frame(1234, 128.0, src.data(), 0, src_frames, pair));
    CHECK(pair[0] == src[static_cast<size_t>(1362) * 2] && pair[1] == src[static_cast<size_t>(1362) * 2 + 1]);
    // Deterministic CPU evidence (includes per-frame fractional kernel recomputation).
    const auto t0 = std::chrono::steady_clock::now();
    const int bench = 20000;
    int64_t checksum = 0;
    for (int k = 0; k < bench; ++k) {
        int16_t pair2[2];
        rs.frame(f0 + k, origin, src.data(), 0, src_frames, pair2);
        checksum += pair2[0];
    }
    const auto t1 = std::chrono::steady_clock::now();
    const double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
    std::printf("  resampler CPU: %d frames in %.2f ms (%.3f us/frame), checksum=%lld\n", bench, ms,
                ms * 1000.0 / bench, (long long)checksum);
    CHECK(ms < 2000.0 && checksum != 0);
}

static int64_t fixture_frames48(const testmedia::AacFixture& f) {
    int64_t n = 0;
    if (!xc::mp4_ticks_to_frames48(f.presentation_frames, static_cast<uint32_t>(f.rate), &n)) return 0;
    return n;
}

#if defined(_WIN32)
static bool decode_full_mp4(const testmedia::AacFixture& f, const std::vector<uint8_t>& mp4,
                            std::vector<int16_t>& pcm, int64_t* end_out, bool check_inst = false) {
    using namespace xc;
    auto sh = std::make_shared<Shared>();
    Track t(51, sh, static_cast<int64_t>(mp4.size()), 0, true);
    if (t.feed(0, mp4.data(), mp4.size()) != XC_OK) return false;
    if (!t.ready.load()) return false;
    MtaThreadScope mta_scope;
    if (!mta_scope.ok()) return false;
    DecoderContext ctx;
    for (int i = 0; i < 20000; ++i) {
        if (!t.decode_some(0, 48000ll * 60, 64, &ctx)) break;
    }
    xc_track_info ti{};
    t.info(&ti);
    if (ti.error != 0) {
        std::printf("  decode_full error=%d ctx=%s\n", (int)ti.error, ctx.error().c_str());
        return false;
    }
    const int64_t total = fixture_frames48(f);
    if (ti.duration_samples != total) {
        std::printf("  decode_full end=%lld expected=%lld\n", (long long)ti.duration_samples, (long long)total);
        return false;
    }
    pcm.assign(static_cast<size_t>(total) * 2, 0);
    int64_t pos = 0;
    while (pos < total) {
        int64_t n = std::min<int64_t>(960, total - pos);
        if (!t.orig.read_if_ready(pos, n, pcm.data() + pos * 2)) {
            int64_t miss = t.orig.first_missing(0, total);
            std::printf("  decode_full read fail at pos=%lld first_missing=%lld total=%lld\n", (long long)pos,
                        (long long)miss, (long long)total);
            return false;
        }
        pos += n;
    }
    if (check_inst) {
        // Final partial readiness must hold for original and both instrumental stores after writing those stores.
        const uint32_t e_inst = t.inst_reset(false);
        const uint32_t e_host = t.inst_reset(true);
        pos = 0;
        while (pos < total) {
            const int64_t n = std::min<int64_t>(960, total - pos);
            if (t.inst_write(e_inst, pos, pcm.data() + pos * 2, static_cast<size_t>(n), false) != XC_OK) return false;
            if (t.inst_write(e_host, pos, pcm.data() + pos * 2, static_cast<size_t>(n), true) != XC_OK) return false;
            pos += n;
        }
        if (t.orig.ready_run(0, total) != total || t.inst.ready_run(0, total) != total ||
            t.host_inst.ready_run(0, total) != total) {
            std::printf("  ready_run fail total=%lld orig=%lld inst=%lld host=%lld\n", (long long)total,
                        (long long)t.orig.ready_run(0, total), (long long)t.inst.ready_run(0, total),
                        (long long)t.host_inst.ready_run(0, total));
            return false;
        }
        const int64_t last_block = ((total - 1) / 960) * 960;
        const int64_t tail = total - last_block;
        if (t.orig.ready_run(last_block, tail) != tail || t.inst.ready_run(last_block, tail) != tail ||
            t.host_inst.ready_run(last_block, tail) != tail) {
            return false;
        }
        if (t.inst_ready_until(0, false) != total || t.inst_ready_until(0, true) != total) return false;
    }
    *end_out = ti.duration_samples;
    sh->retirer.collect(~0ull, true);
    return true;
}

static bool decode_seek_mp4(const testmedia::AacFixture& f, const std::vector<uint8_t>& mp4, int64_t seek_frame,
                            int64_t frames_to_check, std::vector<int16_t>& out) {
    using namespace xc;
    auto sh = std::make_shared<Shared>();
    Track t(52, sh, static_cast<int64_t>(mp4.size()), 0, true);
    if (t.feed(0, mp4.data(), mp4.size()) != XC_OK) return false;
    if (!t.ready.load()) return false;
    MtaThreadScope mta_scope;
    if (!mta_scope.ok()) return false;
    DecoderContext ctx;
    const int64_t total = fixture_frames48(f);
    const int64_t to = std::min(total, seek_frame + frames_to_check);
    if (to <= seek_frame) return false;
    for (int i = 0; i < 20000; ++i) {
        if (!t.decode_some(seek_frame, to, 64, &ctx)) break;
    }
    xc_track_info ti{};
    t.info(&ti);
    if (ti.error != 0) return false;
    out.assign(static_cast<size_t>(to - seek_frame) * 2, 0);
    int64_t pos = seek_frame;
    while (pos < to) {
        int64_t n = std::min<int64_t>(960, to - pos);
        if (!t.orig.read_if_ready(pos, n, out.data() + (pos - seek_frame) * 2)) return false;
        pos += n;
    }
    sh->retirer.collect(~0ull, true);
    return true;
}
#endif
static double snr_db_at(const std::vector<int16_t>& ref, size_t ref_off, const std::vector<int16_t>& test,
                        size_t test_off, size_t count) {
    double sig = 0.0, err = 0.0;
    for (size_t i = 0; i < count && ref_off + i < ref.size() && test_off + i < test.size(); ++i) {
        double a = ref[ref_off + i];
        double b = test[test_off + i];
        sig += a * a;
        err += (a - b) * (a - b);
    }
    if (sig <= 0.0) return 0.0;
    if (err <= 0.0) return 999.0;
    return 10.0 * std::log10(sig / err);
}
static double snr_db(const std::vector<int16_t>& ref, const std::vector<int16_t>& test, size_t from, size_t to) {
    return snr_db_at(ref, from, test, from, to > from ? to - from : 0);
}

static void test_aac_seek_and_drain() {
#if defined(_WIN32)
    using namespace xc;
    using namespace testmedia;
    RealFixtures& rf = real_fixtures();
    const bool decoder_lc = (xc_decoder_mask() & static_cast<uint32_t>(kDecoderMp4Lc)) != 0;
    if (!rf.ok || !decoder_lc) {
        if (full_rig_required()) {
            std::printf("FAIL required full-rig real-LC suite (encoder=%d decoder=%d)\n", rf.ok ? 1 : 0,
                        decoder_lc ? 1 : 0);
            CHECK(rf.ok);
            CHECK(decoder_lc);
        } else {
            std::printf("  real-LC decode suite detail: encoder=%d decoder=%d, 4 rate/channel pairs\n", rf.ok ? 1 : 0,
                        decoder_lc ? 1 : 0);
            skip_suite("required real-LC decode suite");
        }
        return;
    }
    struct Case {
        const AacFixture* f;
        int rate;
        int channels;
    };
    Case cases[4] = {{&rf.f48_2, 48000, 2}, {&rf.f44_2, 44100, 2}, {&rf.f48_1, 48000, 1}, {&rf.f44_1, 44100, 1}};
    std::vector<int16_t> seq48;
    for (const auto& c : cases) {
        const AacFixture& f = *c.f;
        CHECK(f.from_encoder && f.aus.size() > 0 && f.rate == c.rate && f.channels == c.channels);
        CHECK(f.asc.size() >= 2 && (f.asc[0] >> 3) == 2);  // full ASC after MF prefix, LC object type
        auto mp4 = build_mp4(f, Mp4Options{});
        std::vector<int16_t> seq;
        int64_t end = 0;
        bool ok = decode_full_mp4(f, mp4, seq, &end, true);
        if (!ok) {
            std::printf("  decode_full failed rate=%d ch=%d aus=%zu pres=%lld\n", c.rate, c.channels, f.aus.size(),
                        (long long)f.presentation_frames);
        }
        CHECK(ok);
        if (!ok) continue;
        const int64_t total48 = fixture_frames48(f);
        CHECK(end == total48);  // exact post-trim length, including partial final block
        if (c.rate == 48000 && c.channels == 2) seq48 = seq;
        // Required independent same-AU reference conversion, aligned >= 60 dB for all four pairs.
        RefDecode ref = reference_decode(f);
        CHECK(ref.ok && ref.frames >= f.total_decode_frames - 1024);
        if (ref.ok) {
            std::vector<int16_t> ref48;
            reference_convert48(ref, f, static_cast<uint32_t>(f.rate), f.trim_delay_ticks, total48, ref48);
            double snr = snr_db(ref48, seq, 0, seq.size());
            if (snr < 60.0) std::printf("  reference SNR %.1f dB rate=%d ch=%d\n", snr, c.rate, c.channels);
            CHECK(snr >= 60.0);
            // Explicit impulse alignment checks: source impulses at 2000, middle, and near end.
            const int64_t frames_src = static_cast<int64_t>(c.rate) * 6 - 777;
            const int64_t impulses[3] = {2000, frames_src / 2, frames_src - 4000};
            bool stereo = c.channels == 2;
            for (int64_t imp : impulses) {
                const int64_t expect = static_cast<int64_t>(std::floor(
                    static_cast<double>(imp - f.trim_delay_ticks) * 48000.0 / static_cast<double>(c.rate)));
                if (expect < 8 || expect + 8 >= total48) continue;
                int best_i = static_cast<int>(expect - 8);
                int best_v = 0;
                for (int64_t j = std::max<int64_t>(0, expect - 8); j <= std::min<int64_t>(total48 - 1, expect + 8); ++j) {
                    int v = std::abs(static_cast<int>(seq[static_cast<size_t>(j) * 2]));
                    if (v > best_v) { best_v = v; best_i = static_cast<int>(j); }
                }
                CHECK(best_v >= 1500 && std::abs(best_i - static_cast<int>(expect)) <= 4);
                // Reference conversion peaks at the same presentation frame (within one output frame).
                int ref_best_i = best_i;
                int ref_best_v = 0;
                for (int64_t j = std::max<int64_t>(0, expect - 8); j <= std::min<int64_t>(total48 - 1, expect + 8); ++j) {
                    int v = std::abs(static_cast<int>(ref48[static_cast<size_t>(j) * 2]));
                    if (v > ref_best_v) { ref_best_v = v; ref_best_i = static_cast<int>(j); }
                }
                if (std::abs(ref_best_i - best_i) > 1) {
                    std::printf("  impulse align diff rate=%d ch=%d imp=%lld got=%d ref=%d\n", c.rate, c.channels,
                                (long long)imp, best_i, ref_best_i);
                }
                CHECK(std::abs(ref_best_i - best_i) <= 1);
                if (stereo) {
                    // Right channel impulse has opposite sign and must remain aligned too.
                    const int rv = static_cast<int>(seq[static_cast<size_t>(best_i) * 2 + 1]);
                    CHECK(std::abs(rv) >= 1200);
                }
            }
        } else {
            CHECK(false);  // required positive gate must not silently pass without reference decode
        }
        if (f.from_encoder) {
            int peak = 0;
            for (int16_t s : seq) peak = std::max(peak, std::abs(static_cast<int>(s)));
            CHECK(peak > 1000);
        }
        // Seeks: beginning, middle non-grid, near EOF / final partial block.
        struct Seek { int64_t frame; int64_t len; };
        Seek seeks[4] = {
            {0, 12000},
            {total48 / 2 + 137, 16000},
            {total48 - 5000 + 77, 6000},
            {std::max<int64_t>(0, total48 - 3000), 4000},
        };
        for (const auto& s : seeks) {
            if (s.frame >= total48) continue;
            std::vector<int16_t> got;
            bool sok = decode_seek_mp4(f, mp4, s.frame, s.len, got);
            CHECK(sok);
            if (!sok) continue;
            size_t frames = got.size() / 2;
            double snr = snr_db_at(seq, static_cast<size_t>(s.frame) * 2, got, 0, frames * 2);
            if (snr < 60.0) {
                std::printf("  seek %lld SNR %.1f dB rate=%d ch=%d\n", static_cast<long long>(s.frame), snr, c.rate,
                            c.channels);
            }
            CHECK(snr >= 60.0);
        }
        // Same-track repeated backward/forward seeks after PCM eviction and near-EOF reset on a finished context.
        {
            auto sh = std::make_shared<Shared>();
            Track t(53, sh, static_cast<int64_t>(mp4.size()), 0, true);
            CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
            MtaThreadScope mta_scope;
            CHECK(mta_scope.ok());
            if (!mta_scope.ok()) continue;
            DecoderContext ctx;
            for (int i = 0; i < 20000; ++i) {
                if (!t.decode_some(0, total48, 64, &ctx)) break;
            }
            CHECK(t.orig.first_missing(0, total48) == total48);
            const int64_t blocks[3] = {((total48 / 3) / 960) * 960, ((total48 / 5) / 960) * 960,
                                       std::max<int64_t>(0, ((total48 - 4800) / 960) * 960)};
            for (int si = 0; si < 3; ++si) {
                const int64_t block = blocks[si];
                const int64_t len = std::min<int64_t>(9600, total48 - block);
                t.orig.evict_outside(0, 0, &sh->retirer, &sh->gen);
                sh->retirer.collect(~0ull, true);
                for (int i = 0; i < 20000; ++i) {
                    if (!t.decode_some(block, block + len, 64, &ctx)) break;
                }
                std::vector<int16_t> got(static_cast<size_t>(len) * 2);
                int64_t pos = block;
                bool bok = true;
                while (pos < block + len) {
                    const int64_t n = std::min<int64_t>(960, block + len - pos);
                    if (!t.orig.read_if_ready(pos, n, got.data() + (pos - block) * 2)) { bok = false; break; }
                    pos += n;
                }
                CHECK(bok);
                CHECK(t.orig.ready_run(block, len) == len);
                if (bok) {
                    double snr = snr_db_at(seq, static_cast<size_t>(block) * 2, got, 0, static_cast<size_t>(len) * 2);
                    if (snr < 60.0) std::printf("  same-track seek #%d SNR %.1f dB\n", si, snr);
                    CHECK(snr >= 60.0);
                }
            }
            // M4: a newly bound/recreated DecoderContext instance (as after engine pruning) must force a
            // reset/relocation from preroll instead of continuing with stale Track decode state.
            {
                DecoderContext ctx2;
                const int64_t block = ((total48 / 4) / 960) * 960;
                const int64_t len = std::min<int64_t>(9600, total48 - block);
                t.orig.evict_outside(0, 0, &sh->retirer, &sh->gen);
                sh->retirer.collect(~0ull, true);
                for (int i = 0; i < 20000; ++i) {
                    if (!t.decode_some(block, block + len, 64, &ctx2)) break;
                }
                std::vector<int16_t> got(static_cast<size_t>(len) * 2);
                bool bok = true;
                for (int64_t pos = block; pos < block + len;) {
                    const int64_t n = std::min<int64_t>(960, block + len - pos);
                    if (!t.orig.read_if_ready(pos, n, got.data() + (pos - block) * 2)) { bok = false; break; }
                    pos += n;
                }
                CHECK(bok);
                double snr = bok ? snr_db_at(seq, static_cast<size_t>(block) * 2, got, 0, got.size()) : -1;
                if (snr < 60.0) std::printf("  new-context seek SNR %.1f dB\n", snr);
                CHECK(snr >= 60.0);
            }
            sh->retirer.collect(~0ull, true);
        }
    }
    // H13: multi-AU presentation trim (2112 frames) retains pre-trim AUs and filter history.
    {
        AacFixture f = rf.f48_2;
        f.trim_delay_ticks = 2112;
        f.presentation_frames = f.total_decode_frames - 2112 - 333;  // partial final block
        auto mp4 = build_mp4(f, Mp4Options{});
        std::vector<int16_t> seq;
        int64_t end = 0;
        CHECK(decode_full_mp4(f, mp4, seq, &end, true));
        const int64_t total48 = fixture_frames48(f);
        CHECK(end == total48);
        RefDecode ref = reference_decode(f);
        CHECK(ref.ok);
        if (ref.ok) {
            std::vector<int16_t> ref48;
            reference_convert48(ref, f, static_cast<uint32_t>(f.rate), f.trim_delay_ticks, total48, ref48);
            double snr = snr_db(ref48, seq, 0, seq.size());
            if (snr < 60.0) std::printf("  trim2112 reference SNR %.1f dB\n", snr);
            CHECK(snr >= 60.0);
        }
        std::vector<int16_t> got;
        CHECK(decode_seek_mp4(f, mp4, total48 / 2 + 77, 12000, got));
        double snr_seek = snr_db_at(seq, static_cast<size_t>(total48 / 2 + 77) * 2, got, 0, got.size());
        if (snr_seek < 60.0) std::printf("  trim2112 seek SNR %.1f dB\n", snr_seek);
        CHECK(snr_seek >= 60.0);
    }
    // H13: coarse media timescale 88200 with 44.1 kHz -> fractional presentation origin 128.5.
    {
        AacFixture f = rf.f44_2;
        f.trim_delay_ticks = 257;  // 257 / 88200 * 44100 = 128.5 source frames
        const int64_t origin_num = f.trim_delay_ticks * static_cast<int64_t>(f.rate);
        CHECK(static_cast<uint32_t>(f.rate) == 44100 && (origin_num % 88200) == 44100);  // .5 fractional
        Mp4Options o;
        o.media_timescale = 88200;
        auto mp4 = build_mp4(f, o);
        std::vector<int16_t> seq;
        int64_t end = 0;
        CHECK(decode_full_mp4(f, mp4, seq, &end, true));
        const int64_t total48 = fixture_frames48(f);
        CHECK(end == total48);
        RefDecode ref = reference_decode(f);
        CHECK(ref.ok);
        if (ref.ok) {
            std::vector<int16_t> ref48;
            reference_convert48(ref, f, 88200, 257, total48, ref48);
            double snr = snr_db(ref48, seq, 0, seq.size());
            if (snr < 60.0) std::printf("  coarse 88200 frac-origin reference SNR %.1f dB\n", snr);
            CHECK(snr >= 60.0);
        }
        for (int64_t seek : {total48 / 2 + 311, total48 - 6000 + 53}) {
            if (seek < 0 || seek >= total48) continue;
            std::vector<int16_t> got;
            CHECK(decode_seek_mp4(f, mp4, seek, 10000, got));
            double snr = snr_db_at(seq, static_cast<size_t>(seek) * 2, got, 0, got.size());
            if (snr < 60.0) std::printf("  coarse seek %lld SNR %.1f dB\n", (long long)seek, snr);
            CHECK(snr >= 60.0);
        }
        // Repeated arbitrary resets on one track near EOF (backward/forward, context finish -> reset).
        auto sh = std::make_shared<Shared>();
        Track t(55, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        MtaThreadScope mta_scope;
        CHECK(mta_scope.ok());
        if (mta_scope.ok()) {
            DecoderContext ctx;
            const int64_t blocks[4] = {total48 - 4800, 20000, total48 - 2400, 5000};
            for (int k = 0; k < 4; ++k) {
                const int64_t b = std::max<int64_t>(0, (blocks[k] / 960) * 960);
                const int64_t len = std::min<int64_t>(4800, total48 - b);
                t.orig.evict_outside(0, 0, &sh->retirer, &sh->gen);
                sh->retirer.collect(~0ull, true);
                for (int i = 0; i < 20000; ++i) {
                    if (!t.decode_some(b, b + len, 64, &ctx)) break;
                }
                std::vector<int16_t> got(static_cast<size_t>(len) * 2);
                bool bok = true;
                for (int64_t pos = b; pos < b + len;) {
                    const int64_t n = std::min<int64_t>(960, b + len - pos);
                    if (!t.orig.read_if_ready(pos, n, got.data() + (pos - b) * 2)) { bok = false; break; }
                    pos += n;
                }
                CHECK(bok);
                double snr = bok ? snr_db_at(seq, static_cast<size_t>(b) * 2, got, 0, got.size()) : -1;
                if (snr < 60.0) std::printf("  repeated reset #%d at %lld SNR %.1f dB\n", k, (long long)b, snr);
                CHECK(snr >= 60.0);
            }
        }
        sh->retirer.collect(~0ull, true);
    }
    // H13 truly coarse media timescale 1000 (variable 21/22-tick AU durations): seek invariance and reference.
    {
        AacFixture f = rf.f44_2;
        f.trim_delay_ticks = 0;
        f.presentation_frames = 17640;  // 400 ms media ticks exactly at timescale 1000 -> 19,200 frames48
        Mp4Options o;
        o.media_timescale = 1000;
        auto mp4 = build_mp4(f, o);
        std::vector<int16_t> seq;
        int64_t end = 0;
        CHECK(decode_full_mp4(f, mp4, seq, &end, true));
        const int64_t total48 = fixture_frames48(f);
        CHECK(total48 == 19200);
        CHECK(end == total48);
        RefDecode ref = reference_decode(f);
        CHECK(ref.ok);
        if (ref.ok) {
            std::vector<int16_t> ref48;
            reference_convert48(ref, f, 1000, 0, total48, ref48);
            double snr = snr_db(ref48, seq, 0, seq.size());
            if (snr < 60.0) std::printf("  coarse 1000 reference SNR %.1f dB\n", snr);
            CHECK(snr >= 60.0);
        }
        std::vector<int16_t> got;
        CHECK(decode_seek_mp4(f, mp4, 7000, 4800, got));
        double snr = snr_db_at(seq, 7000 * 2, got, 0, got.size());
        if (snr < 60.0) std::printf("  coarse 1000 seek SNR %.1f dB\n", snr);
        CHECK(snr >= 60.0);
    }
    // H13 one-frame boundary: nearest-rounded presentation length is one frame above floored tail; the
    // decoder zero-extends only that boundary frame and publishes the exact indexed length.
    {
        AacFixture f = rf.f44_2;
        f.trim_delay_ticks = 0;
        f.presentation_frames = f.total_decode_frames;
        const int64_t total48 = fixture_frames48(f);
        const int64_t avail = static_cast<int64_t>(
            std::floor(static_cast<double>(f.total_decode_frames) * 48000.0 / static_cast<double>(f.rate) + 1e-9));
        CHECK(total48 == avail + 1);
        auto mp4 = build_mp4(f, Mp4Options{});
        std::vector<int16_t> seq;
        int64_t end = 0;
        CHECK(decode_full_mp4(f, mp4, seq, &end, true));
        CHECK(end == total48);
        RefDecode ref = reference_decode(f);
        CHECK(ref.ok);
        if (ref.ok) {
            std::vector<int16_t> ref48;
            reference_convert48(ref, f, static_cast<uint32_t>(f.rate), 0, total48, ref48);
            double snr = snr_db(ref48, seq, 0, seq.size());
            if (snr < 60.0) std::printf("  boundary reference SNR %.1f dB\n", snr);
            CHECK(snr >= 60.0);
        }
    }
    // H12: cold non-grid seek into a 250 ms leading empty edit completes the mixer block across the lead/media
    // join and subtracts the lead consistently.
    {
        const AacFixture& f = rf.f48_2;
        Mp4Options o;
        o.leading_empty_edit = true;
        o.empty_edit_ms = 250;
        auto mp4 = build_mp4(f, o);
        auto sh = std::make_shared<Shared>();
        Track t(54, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        CHECK(t.ready.load());
        MtaThreadScope mta_scope;
        CHECK(mta_scope.ok());
        if (mta_scope.ok()) {
            DecoderContext ctx;
            const int64_t lead = 250 * 48;
            const int64_t want = ((lead + 13200 + 959) / 960) * 960;
            for (int i = 0; i < 2000 && t.orig.ready_run(0, want) < want; ++i) {
                if (!t.decode_some(137, want, 64, &ctx)) break;
            }
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.error == 0);
            const int64_t block_end = ((lead + 960) / 960) * 960;  // block that crosses the lead/media join
            CHECK(t.orig.ready_run(0, block_end) == block_end);
            int64_t cross_start = (lead / 960) * 960;
            int64_t cross_len = std::min<int64_t>(block_end - cross_start, 1920);
            CHECK(t.orig.ready_run(cross_start, cross_len) == cross_len);
            std::vector<int16_t> silent(static_cast<size_t>(lead) * 2);
            CHECK(t.orig.read_if_ready(0, lead, silent.data()));
            bool all_zero = true;
            for (int16_t s : silent) all_zero = all_zero && s == 0;
            CHECK(all_zero);
            CHECK(!seq48.empty());
            if (seq48.size() >= 24000) {
                std::vector<int16_t> got(static_cast<size_t>(9600) * 2);
                int64_t pos = lead;
                bool ok = true;
                while (pos < lead + 9600) {
                    const int64_t n = std::min<int64_t>(960, lead + 9600 - pos);
                    if (!t.orig.read_if_ready(pos, n, got.data() + (pos - lead) * 2)) { ok = false; break; }
                    pos += n;
                }
                CHECK(ok);
                if (ok) {
                    double snr = snr_db_at(seq48, 0, got, 0, got.size());
                    if (snr < 60.0) std::printf("  leading-edit media SNR %.1f dB\n", snr);
                    CHECK(snr >= 60.0);
                }
            }
        }
        sh->retirer.collect(~0ull, true);
    }
#else
    report_skip_or_fail_suite("real-LC decode suite (non-Windows Media Foundation unavailable)");
#endif
}

// H-F: decode-only silent LC suite is reachable on a decode-only rig (MF decoder present, encoder absent).
static void test_aac_decode_only_silence() {
#if defined(_WIN32)
    using namespace xc;
    using namespace testmedia;
    uint32_t mask = xc_decoder_mask();
    if ((mask & static_cast<uint32_t>(kDecoderMp4Lc)) == 0) {
        if (full_rig_required()) {
            std::printf("FAIL decode-only silent LC suite (required full-rig MF LC unavailable)\n");
            CHECK(false);
        }
        skip_suite("decode-only silent LC suite (MF LC unavailable)");
        return;
    }
    AacFixture f = synthetic_fixture(48000, 2, 24);
    auto mp4 = build_mp4(f, Mp4Options{});
    std::vector<int16_t> seq;
    int64_t end = 0;
    CHECK(decode_full_mp4(f, mp4, seq, &end, true));
    const int64_t total48 = fixture_frames48(f);
    CHECK(end == total48);
    int peak = 0;
    int nonzero = 0;
    for (int16_t s : seq) {
        peak = std::max(peak, std::abs(static_cast<int>(s)));
        if (s != 0) ++nonzero;
    }
    std::printf("  silent LC frames=%lld peak=%d nonzero=%d\n", (long long)total48, peak, nonzero);
    CHECK(peak <= 2 && nonzero <= static_cast<int>(seq.size() / 100));
    // W3-G fix6 H3: invalidate the next-slot generation between AAC AU consumption and PCM publication.
    // The rejected stale output must clear aac_pending_au_ and invalidate decoder continuation so the next
    // pass resets and relocates from preroll instead of resubmitting the consumed AU (MF format error).
    {
        auto sh = std::make_shared<Shared>();
        Track t(778, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        CHECK(t.ready.load());
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            DecoderContext ctx;
            t.set_role_and_bump(kRoleNext);
            track_test_reset_aac_observability();
            track_test_invalidate_after_decoded_aus(4);
            bool done = false;
            for (int i = 0; i < 4000; ++i) {
                DecodeSnapshot snap = t.op_snapshot();
                snap.from = 0;
                snap.to = total48;
                const bool worked = t.decode_some_snapshot(snap, 8, &ctx);
                xc_track_info ti{};
                t.info(&ti);
                if (ti.error != 0) break;
                if (t.orig.first_missing(0, total48) == total48) {
                    done = true;
                    break;
                }
                (void)worked;
            }
            track_test_invalidate_after_decoded_aus(0);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.error == 0);
            CHECK(done);
            CHECK(t.orig.first_missing(0, total48) == total48);
            // The injected generation change must actually have rejected a stale PCM publication and forced
            // the subsequent continuation reset (eventual decode alone does not prove the branch ran).
            CHECK(track_test_stale_pcm_rejects() >= 1);
            CHECK(track_test_stale_aac_resets() >= 1);
        }
        sh->retirer.collect(~0ull, true);
    }
#else
    report_skip_or_fail_suite("decode-only silent LC suite (non-Windows MF unavailable)");
#endif
}
#if defined(_WIN32)
// H10: partial non-block-aligned 5 s edit in an hour-long fragmented resource with a 30 s preload limit.
static void test_aac_fix2_decode() {
    using namespace xc;
    using namespace testmedia;
    uint32_t mask = xc_decoder_mask();
    if ((mask & static_cast<uint32_t>(kDecoderMp4Lc)) == 0) {
        if (full_rig_required()) {
            std::printf("FAIL W3-A fix2 decode gates (required full-rig MF LC unavailable)\n");
            CHECK(false);
        }
        skip_suite("W3-A fix2 decode gates (MF LC unavailable)");
        return;
    }
    // H-B: nonzero first tfdt=2048 + matching elst through Track::decode_some.
    {
        AacFixture tf = synthetic_fixture(48000, 2, 24);
        tf.trim_delay_ticks = 2048;
        tf.presentation_frames = tf.total_decode_frames - 2048 - 333;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = true;
        o.tfdt_bias = 2048;
        o.fragment_count = 4;
        auto mp4 = build_mp4(tf, o);
        std::vector<int16_t> seq;
        int64_t end = 0;
        bool ok = decode_full_mp4(tf, mp4, seq, &end, true);
        if (!ok) std::printf("  H-B nonzero-tfdt edit Track decode failed\n");
        CHECK(ok);
        CHECK(end == fixture_frames48(tf));
    }
    // M-F: stalled and out-of-order page feeds suspend decode without marking silence ready.
    {
        AacFixture f = synthetic_fixture(48000, 2, 24);
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto mp4 = build_mp4(f, Mp4Options{}, &ranges);
        auto sh = std::make_shared<Shared>();
        Track t(73, sh, static_cast<int64_t>(mp4.size()), 0, true);
        const int64_t payload_start = ranges.front().first;
        CHECK(t.feed(0, mp4.data(), static_cast<size_t>(payload_start)) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            DecoderContext ctx;
            const int64_t total = fixture_frames48(f);
            CHECK(!t.decode_some(0, total, 64, &ctx));
            CHECK(t.orig.first_missing(0, total) == 0);  // no silence/garbage marked ready while bytes stall
            const int64_t payload_end = ranges.back().second;
            const int64_t mid = payload_start + (payload_end - payload_start) / 2;
            CHECK(t.feed(mid, mp4.data() + mid, static_cast<size_t>(payload_end - mid)) == XC_OK);
            CHECK(!t.decode_some(0, total, 64, &ctx));
            CHECK(t.orig.first_missing(0, total) == 0);
            CHECK(t.feed(payload_start, mp4.data() + payload_start, static_cast<size_t>(mid - payload_start)) == XC_OK);
            for (int i = 0; i < 500; ++i) {
                if (!t.decode_some(0, total, 64, &ctx)) break;
            }
            t.info(&ti);
            CHECK(ti.error == 0 && ti.duration_samples == total);
            CHECK(t.orig.first_missing(0, total) == total);
        }
        sh->retirer.collect(~0ull, true);
    }
    // M-C: 500 mostly-silent AUs (>10 s) unproven fragmented stream with a tiny file; old L*48 capacity
    // would truncate/fail. Provisional mvhd duration is reported before EOF; exact end is 500*1024.
    {
        const int aus_count = 500;
        AacFixture f = synthetic_fixture(48000, 2, aus_count);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        auto mp4 = build_mp4(f, o);
        auto sh = std::make_shared<Shared>();
        Track t(72, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        const int64_t total = static_cast<int64_t>(aus_count) * 1024;
        CHECK(ti.header_ready && ti.error == 0);
        if (ti.duration_samples != total) {
            std::printf("  M-C provisional duration=%lld expected=%lld file=%zu\n", (long long)ti.duration_samples,
                        (long long)total, mp4.size());
        }
        CHECK(ti.duration_samples == total);
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            DecoderContext ctx;
            for (int i = 0; i < 2000; ++i) {
                if (!t.decode_some(0, 48000ll * 60, 64, &ctx)) break;
            }
            t.info(&ti);
            if (ti.error != 0 || ti.duration_samples != total) {
                std::printf("  M-C decode error=%d dur=%lld expected=%lld ctx=%s\n", (int)ti.error,
                            (long long)ti.duration_samples, (long long)total, ctx.error().c_str());
            }
            CHECK(ti.error == 0);
            CHECK(ti.duration_samples == total);
            CHECK(t.orig.first_missing(0, total) == total);
            const int64_t last_block = ((total - 1) / 960) * 960;
            CHECK(t.orig.ready_run(last_block, total - last_block) == total - last_block);
        }
        sh->retirer.collect(~0ull, true);
    }
}

static void test_aac_long_edit_preload() {
    using namespace xc;
    using namespace testmedia;
    RealFixtures& rf = real_fixtures();
    if (!rf.ok || (xc_decoder_mask() & static_cast<uint32_t>(kDecoderMp4Lc)) == 0) {
        if (full_rig_required()) {
            CHECK(rf.ok);
            CHECK((xc_decoder_mask() & static_cast<uint32_t>(kDecoderMp4Lc)) != 0);
        }
        skip_suite("H10 long-edit resource gate (real-LC encoder/decoder unavailable)");
        return;
    }
    AacFixture f;
    f.rate = 48000;
    f.channels = 2;
    f.asc = rf.f48_2.asc;
    const int64_t long_aus = 168750;  // exactly one hour of 1024-frame AUs at 48 kHz
    f.aus.assign(static_cast<size_t>(long_aus), rf.f48_2.aus[0]);
    f.total_decode_frames = long_aus * 1024;
    f.trim_delay_ticks = 128;
    f.presentation_frames = 5 * 48000 + 137;  // non-block-aligned partial 5 s edit
    f.from_encoder = true;
    Mp4Options o;
    o.fragmented = true;
    o.with_sidx = false;
    o.use_elst = true;
    o.fragment_count = 1;
    std::vector<std::pair<int64_t, int64_t>> h10_ranges;
    auto mp4 = build_mp4(f, o, &h10_ranges);
    std::printf("  H10 fixture size=%zu au=%zu first_au_off=%lld second_au_off=%lld\n", mp4.size(), f.aus[0].size(),
                (long long)(h10_ranges.size() > 0 ? h10_ranges[0].first : -1),
                (long long)(h10_ranges.size() > 1 ? h10_ranges[1].first : -1));
    CHECK(mp4.size() > 1000000);
    auto sh = std::make_shared<Shared>();
    Track t(70, sh, static_cast<int64_t>(mp4.size()), 0, true);
    t.set_fetch_limit_ms(30000);
    int64_t fed = 0;
    int steps = 0;
    for (; steps < 20000; ++steps) {
        int64_t from = 0, to = 0;
        if (!t.next_fetch(128 * 1024, &from, &to)) break;
        CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(mp4.size()) && to - from <= 128 * 1024);
        if (!(from >= 0 && to > from && to <= static_cast<int64_t>(mp4.size()))) break;
        CHECK(t.feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
        fed += to - from;
    }
    CHECK(steps < 20000);
    std::printf("  H10 long-edit preload fed=%lld of %zu bytes\n", (long long)fed, mp4.size());
    // The 30 s preload is bounded by the proven 5 s edit + lookahead; the hour-long discarded tail is not fetched.
    CHECK(fed < static_cast<int64_t>(mp4.size()) / 5 && fed < 2ll * 1024 * 1024);
    xc_track_info ti{};
    t.info(&ti);
    if (!(ti.header_ready && ti.error == 0 && ti.duration_samples == 5 * 48000 + 137)) {
        std::printf("  H10 header info ready=%d err=%d dur=%lld decoded=%lld\n", (int)ti.header_ready, (int)ti.error,
                    (long long)ti.duration_samples, (long long)ti.decoded_until);
    }
    CHECK(ti.header_ready && ti.error == 0 && ti.duration_samples >= 5 * 48000 + 137);
    CHECK(ti.bytes_resident > 0 && ti.bytes_resident < 2ll * 1024 * 1024);  // sparse preload peak stays bounded
    MtaThreadScope mta_scope;
    CHECK(mta_scope.ok());
    if (mta_scope.ok()) {
        DecoderContext ctx;
        int h10_iters = 0;
        for (int i = 0; i < 2000; ++i) {
            h10_iters = i + 1;
            if (!t.decode_some(0, 48000ll * 30, 64, &ctx)) break;
        }
        t.info(&ti);
        const int64_t total = 5 * 48000 + 137;
        std::printf("  H10 post-decode iters=%d dur=%lld decoded=%lld err=%d miss=%lld ctxErr=%s ctxConf=%d\n",
                    h10_iters, (long long)ti.duration_samples, (long long)ti.decoded_until, (int)ti.error,
                    (long long)t.orig.first_missing(0, total), ctx.error().c_str(), ctx.configured() ? 1 : 0);
        if (ti.error != 0) std::printf("  H10 decode error=%d ctx=%s\n", (int)ti.error, ctx.error().c_str());
        CHECK(ti.error == 0);
        CHECK(ti.duration_samples == total);
        const int64_t block_end = ((total + 959) / 960) * 960;
        CHECK(t.orig.ready_run(0, total) == total);
        const int64_t last_block = ((total - 1) / 960) * 960;
        CHECK(t.orig.ready_run(last_block, total - last_block) == total - last_block);
        CHECK(block_end >= total);
    }
    sh->retirer.collect(~0ull, true);
}

#if defined(_WIN32)
// W3-A fix 3 decode/track regressions (R11, R12, R14, R16, R27, R29, R4 long-stream eviction).
static void test_w3a_fix3_decode() {
    using namespace xc;
    using namespace testmedia;
    uint32_t mask = xc_decoder_mask();
    if ((mask & static_cast<uint32_t>(kDecoderMp4Lc)) == 0) {
        if (full_rig_required()) {
            std::printf("FAIL W3-A fix3 decode gates (required full-rig MF LC unavailable)\n");
            CHECK(false);
        }
        skip_suite("W3-A fix3 decode gates (MF LC unavailable)");
        return;
    }
    // R27: a short request ending inside the mixed lead/media join block must complete the whole block
    // (real media suffix), without inventing post-lead silence.
    {
        RealFixtures& rf = real_fixtures();
        AacFixture f = rf.ok ? rf.f48_2 : synthetic_fixture(48000, 2, 24);
        f.trim_delay_ticks = 0;
        f.presentation_frames = std::max<int64_t>(24000, f.total_decode_frames - 2000);
        if (f.presentation_frames > f.total_decode_frames) f.presentation_frames = f.total_decode_frames - 333;
        Mp4Options o;
        o.leading_empty_edit = true;
        o.empty_edit_ms = 250;  // lead = 12,000; join block 11,520..12,480
        auto mp4 = build_mp4(f, o);
        auto sh = std::make_shared<Shared>();
        Track t(301, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        CHECK(t.ready.load());
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            DecoderContext ctx;
            for (int i = 0; i < 400; ++i) {
                if (t.orig.ready_run(11520, 960) == 960) break;
                if (!t.decode_some(0, 11900, 64, &ctx)) break;
            }
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.error == 0);
            CHECK(t.orig.ready_run(11520, 960) == 960);  // join block fully ready from a short request
            if (rf.ok) {
                std::vector<int16_t> block(960 * 2);
                CHECK(t.orig.read_if_ready(11520, 960, block.data()));
                bool pre_zero = true, media_nonzero = false;
                for (int i = 0; i < 480; ++i) {
                    if (block[i * 2] != 0 || block[i * 2 + 1] != 0) pre_zero = false;
                }
                for (int i = 480; i < 960; ++i) {
                    if (block[i * 2] != 0 || block[i * 2 + 1] != 0) media_nonzero = true;
                }
                CHECK(pre_zero);
                CHECK(media_nonzero);
            }
        }
        sh->retirer.collect(~0ull, true);
    }
    // R11: fragmented deferred iTunSMPB playback matches probe outcome (valid trims at EOF; inconsistent
    // understated tag fails at EOF like validate_all instead of truncating early).
    {
        AacFixture it = synthetic_fixture(48000, 2, 24);
        it.trim_delay_ticks = 128;
        it.presentation_frames = it.total_decode_frames - 128 - 333;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.use_itun = true;
        o.fragment_count = 2;
        auto valid = build_mp4(it, o);
        std::vector<int16_t> seq;
        int64_t end = 0;
        CHECK(decode_full_mp4(it, valid, seq, &end, false));
        CHECK(end == fixture_frames48(it));
        Mp4Options bad = o;
        bad.itun_understated = true;
        auto invalid = build_mp4(it, bad);
        auto sh = std::make_shared<Shared>();
        Track t(302, sh, static_cast<int64_t>(invalid.size()), 0, true);
        CHECK(t.feed(0, invalid.data(), invalid.size()) == XC_OK);
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            DecoderContext ctx;
            for (int i = 0; i < 200; ++i) {
                if (!t.decode_some(0, 48000ll * 60, 64, &ctx)) break;
            }
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.error == XC_ERR_FORMAT);
        }
        sh->retirer.collect(~0ull, true);
    }
    // R12: zero-mvhd/no-sidx, no per-sample trun fields, 4-byte silent mono 44.1 kHz x 2000 AUs decodes
    // to full length without exhausting capacity.
    {
        AacFixture mono = synthetic_fixture(44100, 1, 2000);
        CHECK(mono.aus[0].size() == 4);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.use_itun = false;
        o.zero_mvhd_duration = true;
        o.implicit_default_samples = true;
        o.trex_default_size = 4;
        o.fragment_count = 1;
        auto mp4 = build_mp4(mono, o);
        auto sh = std::make_shared<Shared>();
        Track t(305, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            DecoderContext ctx;
            for (int i = 0; i < 200; ++i) {
                if (!t.decode_some(0, 48000ll * 60, 64, &ctx)) break;
            }
            xc_track_info ti{};
            t.info(&ti);
            const int64_t expected_floor = mono.total_decode_frames * 48000LL / 44100LL;
            if (ti.error != 0 || ti.duration_samples < expected_floor - 1 ||
                ti.duration_samples > expected_floor + 1) {
                std::printf("  R12 decode error=%d dur=%lld expected~%lld ctx=%s\n", (int)ti.error,
                            (long long)ti.duration_samples, (long long)expected_floor, ctx.error().c_str());
            }
            CHECK(ti.error == 0);
            CHECK(ti.duration_samples >= expected_floor - 1 && ti.duration_samples <= expected_floor + 1);
            CHECK(t.orig.first_missing(0, ti.duration_samples) == ti.duration_samples);
        }
        sh->retirer.collect(~0ull, true);
    }
    // R29: decode-first scheduling of a corrupt later fragment yields the same XC_ERR_FORMAT as fetch-first.
    {
        AacFixture f = synthetic_fixture(48000, 2, 24);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.fragment_count = 3;
        auto bytes = build_mp4(f, o);
        auto moofs = top_level_boxes(bytes, "moof");
        CHECK(moofs.size() == 3);
        size_t trun_pos = 0;
        bool found = false;
        for (int64_t i = moofs.back().first; i + 16 <= moofs.back().second; ++i) {
            if (std::memcmp(bytes.data() + i, "trun", 4) == 0) { trun_pos = static_cast<size_t>(i); found = true; break; }
        }
        CHECK(found);
        if (found) wr_be32(bytes, trun_pos - 4, 4);
        auto sh = std::make_shared<Shared>();
        Track t(303, sh, static_cast<int64_t>(bytes.size()), 0, true);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            DecoderContext ctx;
            for (int i = 0; i < 100; ++i) {
                if (!t.decode_some(0, 48000ll * 60, 64, &ctx)) break;
            }
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.error == XC_ERR_FORMAT);
        }
        sh->retirer.collect(~0ull, true);
    }
    // R14/M6: worker readiness/session selection race: track installed before feed; the worker captures its
    // first routing observation (unready, no AAC kind) and pauses at the gate, feed publishes the MP4 header
    // during the pause, release defers that pass and the next pass selects the proper context (current/next).
    for (int role = 0; role < 2; ++role) {
        AacFixture f = synthetic_fixture(48000, 2, 12);
        auto mp4 = build_mp4(f, Mp4Options{});
        Engine e(48000, 0);
        auto t = std::make_shared<Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(mp4.size()), 0, true);
        e.test_worker_gate_arm(true);
        if (role == 0) CHECK(e.set_track(t, 0) == XC_OK);
        else CHECK(e.set_next(t) == XC_OK);
        bool entered = e.test_wait_worker_gate_entered(3000);
        CHECK(entered);
        // Feed while worker is paused before ready/kind/context selection.
        CHECK(t->feed(0, mp4.data(), mp4.size()) == XC_OK);
        CHECK(t->ready.load());
        e.test_worker_gate_arm(false);
        e.test_worker_gate_release();
        const int64_t total = fixture_frames48(f);
        bool drained = false;
        for (int w = 0; w < 4000; ++w) {
            xc_track_info ti{};
            t->info(&ti);
            if (ti.error != 0) break;
            if (ti.duration_samples == total && t->orig.first_missing(0, total) == total) {
                drained = true;
                break;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        xc_track_info ti{};
        t->info(&ti);
        if (!drained || ti.error != 0) {
            std::printf("  R14 role=%d drained=%d err=%d dur=%lld total=%lld\n", role, drained ? 1 : 0, (int)ti.error,
                        (long long)ti.duration_samples, (long long)total);
        }
        CHECK(ti.error == 0);
        CHECK(drained);
    }
    // R16/R24: terminal runtime error with a live engine session releases leases and maps to XC_ERR_STATE
    // while the engine is still alive.
    {
        AacFixture f = synthetic_fixture(48000, 2, 24);
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto mp4 = build_mp4(f, Mp4Options{}, &ranges);
        Engine e(48000, 0);
        auto t = std::make_shared<Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(mp4.size()), 0, true);
        // Feed only the header prefix so the live worker acquires the context and stalls on NeedBytes.
        const int64_t payload_start = ranges.front().first;
        CHECK(t->feed(0, mp4.data(), static_cast<size_t>(payload_start)) == XC_OK);
        CHECK(t->ready.load());
        CHECK(e.set_track(t, 0) == XC_OK);
        for (int w = 0; w < 200; ++w) {
            xc_track_info ti{};
            t->info(&ti);
            if (ti.decoded_until == 0 && ti.error == 0) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        aac_test_set_process_output_failure(static_cast<int64_t>(E_OUTOFMEMORY));
        CHECK(t->feed(payload_start, mp4.data() + payload_start, static_cast<size_t>(mp4.size() - payload_start)) ==
              XC_OK);
        int err = 0;
        for (int w = 0; w < 2000; ++w) {
            xc_track_info ti{};
            t->info(&ti);
            err = ti.error;
            if (err != 0) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(err == XC_ERR_STATE);
        bool drained = false;
        for (int w = 0; w < 2000; ++w) {
            if (aac_test_lease_count() == 0 && aac_test_active_transforms() == 0 &&
                aac_test_active_samples() == 0 && aac_test_active_buffers() == 0) {
                drained = true;
                break;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(drained);
        e.stop();
        aac_test_set_process_output_failure(0);
    }
    // R4/R24: >48 MiB long fragmented resource fed one page at a time with worker eviction interleaved
    // after every feed; bounded requests/resident bytes and decoded forward progress.
    {
        AacFixture f = synthetic_fixture(48000, 2, 8);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 2;
        o.between_fragment_padding = 49ll * 1024 * 1024;
        auto mp4 = build_mp4(f, o);
        CHECK(mp4.size() > (48ll << 20));
        auto sh = std::make_shared<Shared>();
        Track t(304, sh, static_cast<int64_t>(mp4.size()), 0, true);
        const int64_t total = f.total_decode_frames;  // no edit/iTun: full 8-AU media length
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            DecoderContext ctx;
            int steps = 0;
            int fetches = 0;
            int64_t max_resident = 0;
            bool done = false;
            for (; steps < 20000; ++steps) {
                xc_track_info ti{};
                t.info(&ti);
                max_resident = std::max(max_resident, ti.bytes_resident);
                CHECK(ti.bytes_resident <= (48ll << 20));
                if (ti.error != 0) break;
                if (ti.header_ready) {
                    for (int k = 0; k < 40; ++k) {
                        if (!t.decode_some(0, 48000ll, 32, &ctx)) break;
                    }
                    t.evict(t.op_position());
                    t.info(&ti);
                    if (ti.error == 0 && ti.duration_samples == total &&
                        t.orig.first_missing(0, total) == total) {
                        done = true;
                        break;
                    }
                }
                int64_t from = 0, to = 0;
                if (t.next_fetch(ByteStore::kPage, &from, &to)) {
                    CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(mp4.size()));
                    CHECK(to - from <= ByteStore::kPage);
                    CHECK(t.feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                    ++fetches;
                    continue;
                }
                // Try a decode pass with no fetch available; stop if no progress.
                bool worked = ti.header_ready ? t.decode_some(0, 48000ll, 32, &ctx) : false;
                if (!worked) break;
            }
            xc_track_info ti{};
            t.info(&ti);
            if (!done || ti.error != 0) {
                std::printf("  R4 long fixture done=%d err=%d steps=%d fetches=%d maxres=%lld dur=%lld total=%lld\n",
                            done ? 1 : 0, (int)ti.error, steps, fetches, (long long)max_resident,
                            (long long)ti.duration_samples, (long long)total);
            }
            CHECK(ti.error == 0);
            CHECK(done);
            CHECK(steps < 20000);
            CHECK(fetches < 2000);
            CHECK(max_resident <= (48ll << 20));
        }
        sh->retirer.collect(~0ull, true);
    }
    // R4/R24/H12: post-ready fragmented cross-page stall + worker eviction/refetch on a >48 MiB
    // resource. Fragment-zero audio is placed beyond page zero, compressed-byte and PCM eviction are
    // established before the backward seek, and all waits use worker barriers / monotonic deadlines.
    {
        AacFixture wf = synthetic_fixture(48000, 2, 2900);
        const int frag0_aus = 100;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts = {frag0_aus, 2900 - frag0_aus};
        const int64_t base_pad = 49ll * 1024 * 1024;
        o.leading_fragment_padding = ByteStore::kPage;  // fragment-zero audio beyond page zero
        o.between_fragment_padding = base_pad;
        std::vector<std::pair<int64_t, int64_t>> r0;
        auto b0 = build_mp4(wf, o, &r0);
        CHECK(r0.size() == 2900);
        const int64_t P = ByteStore::kPage;
        CHECK(r0.front().first > P);  // placement assertion
        const int64_t delta = (P - 2 - (r0[static_cast<size_t>(frag0_aus)].first % P) + P) % P;
        o.between_fragment_padding = base_pad + delta;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto mp4 = build_mp4(wf, o, &ranges);
        CHECK(ranges.size() == 2900);
        CHECK(ranges.front().first > P);
        CHECK(ranges[static_cast<size_t>(frag0_aus) - 1].second > P);
        CHECK(mp4.size() > static_cast<size_t>(48ll * 1024 * 1024));
        const int64_t au0 = ranges[static_cast<size_t>(frag0_aus)].first;
        const int64_t au1 = ranges[static_cast<size_t>(frag0_aus)].second;
        const int64_t split = (au0 / P + 1) * P;
        CHECK(au0 < split && au1 > split);  // first fragment-1 AU crosses a page boundary
        auto moofs = top_level_boxes(mp4, "moof");
        auto frees = top_level_boxes(mp4, "free");
        CHECK(moofs.size() == 2 && !frees.empty());
        const int64_t free_start = frees.front().first;
        CHECK(free_start < moofs[0].first);  // leading padding box sits before fragment zero
        CHECK(free_start < moofs[1].first);
        Engine e(48000, 0);
        auto t = std::make_shared<Track>(e.next_track_id(), e.shared(),
                                         static_cast<int64_t>(mp4.size()), 0, true);
        // Fragmented MP4 header readiness is published when the first moof header is parsed. Feed the
        // complete leading free box + moof0 (but no fragment-zero payload) so the initial ready check
        // covers the real header extent; the worker still has to fetch fragment-zero audio itself.
        CHECK(t->feed(0, mp4.data(), static_cast<size_t>(moofs[0].second)) == XC_OK);
        CHECK(t->ready.load());
        CHECK(e.set_track(t, 0) == XC_OK);
        const int64_t frag0_frames = static_cast<int64_t>(frag0_aus) * 1024;
        const int64_t frag0_progress = frag0_frames - 1024;
        auto now = [] { return std::chrono::steady_clock::now(); };
        auto wake_worker = [&]() { (void)t->feed(0, mp4.data(), 0); };
        bool frag0_ready = false;
        int frag0_fetches = 0;
        int64_t fed_pre_split = 0;
        bool suffix_stalled = false;
        const auto init_deadline = now() + std::chrono::seconds(10);
        while (now() < init_deadline && !frag0_ready) {
            xc_track_info ti{};
            t->info(&ti);
            CHECK(ti.error == 0);
            CHECK(ti.bytes_resident <= (48ll << 20));
            if (ti.error != 0) break;
            if (t->orig.first_missing(0, frag0_progress) >= frag0_progress) {
                frag0_ready = true;
                break;
            }
            int64_t from = 0, to = 0;
            if (t->next_fetch(256 * 1024, &from, &to)) {
                CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(mp4.size()));
                CHECK(to - from <= 256 * 1024);
                if (from < split) {
                    const int64_t fto = std::min<int64_t>(to, split);
                    CHECK(t->feed(from, mp4.data() + from, static_cast<size_t>(fto - from)) == XC_OK);
                    fed_pre_split += fto - from;
                    ++frag0_fetches;
                    continue;
                }
            }
            const uint64_t p = e.test_current_passes();
            wake_worker();
            e.test_wait_current_passes(p + 1, 40);
        }
        if (!frag0_ready) std::printf("  R4 worker fragment 0 not ready (fetches=%d)\n", frag0_fetches);
        CHECK(frag0_ready);
        // Feed the fragment-1 header/prefix up to the page boundary and hold back the AU suffix.
        const auto stall_deadline = now() + std::chrono::seconds(10);
        while (now() < stall_deadline && !suffix_stalled) {
            xc_track_info ti{};
            t->info(&ti);
            CHECK(ti.error == 0);
            if (ti.error != 0) break;
            int64_t from = 0, to = 0;
            if (t->next_fetch(256 * 1024, &from, &to)) {
                CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(mp4.size()));
                CHECK(to - from <= 256 * 1024);
                if (from >= split) {
                    suffix_stalled = true;
                    break;
                }
                const int64_t fto = std::min<int64_t>(to, split);
                CHECK(t->feed(from, mp4.data() + from, static_cast<size_t>(fto - from)) == XC_OK);
                fed_pre_split += fto - from;
                ++frag0_fetches;
                continue;
            }
            const uint64_t p = e.test_current_passes();
            wake_worker();
            e.test_wait_current_passes(p + 1, 40);
        }
        if (!suffix_stalled) {
            xc_track_info tdiag{};
            t->info(&tdiag);
            std::printf("  R4 suffix not stalled fetches=%d resident=%lld pre_split=%lld err=%d\n", frag0_fetches,
                        (long long)tdiag.bytes_resident, (long long)fed_pre_split, (int)tdiag.error);
        }
        CHECK(suffix_stalled);
        // Let one complete worker pass run with the suffix outstanding. Gate the worker inside its
        // decode/evict pass before sampling the completed-pass counter so an already in-flight pass can
        // never satisfy the barrier before observing the outstanding suffix.
        {
            e.test_worker_gate_arm(true);
            wake_worker();
            const bool entered = e.test_wait_worker_gate_entered(2000);
            const uint64_t p = e.test_current_passes();
            uint8_t b0 = 0, b1 = 0;
            const bool prefix_before = t->read_bytes(split - 1, &b0, 1) == 1;
            const bool suffix_before = t->read_bytes(split, &b1, 1) == 0;  // suffix still outstanding
            e.test_worker_gate_release();
            const bool ran = e.test_wait_current_passes(p + 1, 2000);
            e.test_worker_gate_arm(false);
            if (!entered || !prefix_before || !suffix_before || !ran) {
                std::printf("  R4 gate barrier entered=%d prefix=%d suffix_outstanding=%d pass=%d\n",
                            entered ? 1 : 0, prefix_before ? 1 : 0, suffix_before ? 1 : 0, ran ? 1 : 0);
            }
            CHECK(entered);
            CHECK(prefix_before);
            CHECK(suffix_before);
            CHECK(ran);
            uint8_t ba = 0, bb = 0;
            const bool prefix_after = t->read_bytes(split - 1, &ba, 1) == 1;
            const bool suffix_after = t->read_bytes(split, &bb, 1) == 0;
            CHECK(prefix_after);
            CHECK(suffix_after);
        }
        xc_track_info tpartial{};
        t->info(&tpartial);
        CHECK(tpartial.error == 0);
        uint8_t pb = 0;
        const bool kept_partial = t->read_bytes(split - 1, &pb, 1) == 1;
        if (!kept_partial) {
            std::printf("  R4 cross-page partial AU page evicted (resident=%lld pre_split=%lld)\n",
                        (long long)tpartial.bytes_resident, (long long)fed_pre_split);
        }
        CHECK(kept_partial);
        CHECK(tpartial.bytes_resident <= (48ll << 20));
        CHECK(fed_pre_split > 0);
        CHECK(t->feed(split, mp4.data() + split, mp4.size() - static_cast<size_t>(split)) == XC_OK);
        const int64_t lookahead = 60 * 48000;
        bool look_ready = false;
        int look_fetches = 0;
        const auto look_deadline = now() + std::chrono::seconds(15);
        while (now() < look_deadline && !look_ready) {
            xc_track_info ti{};
            t->info(&ti);
            CHECK(ti.error == 0);
            CHECK(ti.bytes_resident <= (48ll << 20));
            if (ti.error != 0) break;
            if (t->orig.first_missing(0, lookahead) >= lookahead) {
                look_ready = true;
                break;
            }
            int64_t from = 0, to = 0;
            if (t->next_fetch(256 * 1024, &from, &to)) {
                CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(mp4.size()));
                CHECK(t->feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                ++look_fetches;
                continue;
            }
            const uint64_t p = e.test_current_passes();
            wake_worker();
            e.test_wait_current_passes(p + 1, 40);
        }
        if (!look_ready) {
            xc_track_info ti{};
            t->info(&ti);
            std::printf("  R4 worker lookahead not ready err=%d dur=%lld decoded=%lld fetches=%d\n",
                        (int)ti.error, (long long)ti.duration_samples, (long long)ti.decoded_until,
                        look_fetches);
        }
        CHECK(look_ready);
        CHECK(look_fetches < 5000);
        // Worker eviction at playhead 0 cannot keep the 49 MiB gap: fragment 1 byte pages are dropped.
        bool frag1_evicted = false;
        const auto frag1_deadline = now() + std::chrono::seconds(5);
        while (now() < frag1_deadline) {
            uint8_t b = 0;
            if (t->read_bytes(ranges[static_cast<size_t>(frag0_aus)].first, &b, 1) == 0) {
                frag1_evicted = true;
                break;
            }
            const uint64_t p = e.test_current_passes();
            wake_worker();
            e.test_wait_current_passes(p + 1, 40);
        }
        if (!frag1_evicted) {
            xc_track_info ti{};
            t->info(&ti);
            std::printf("  R4 worker did not evict fragment 1 byte pages resident=%lld err=%d\n",
                        (long long)ti.bytes_resident, (int)ti.error);
        }
        CHECK(frag1_evicted);
        // Seek beyond the decoded 60 s lookahead: worker refetches fragment 1 bytes and decodes forward.
        const int64_t target = 2850ll * 1024;
        CHECK(e.seek(target) == XC_OK);
        std::vector<std::pair<int64_t, int64_t>> fetched_fwd;
        bool fwd_ready = false;
        const auto fwd_deadline = now() + std::chrono::seconds(15);
        while (now() < fwd_deadline && !fwd_ready) {
            int64_t from = 0, to = 0;
            const bool fetched = t->next_fetch(256 * 1024, &from, &to);
            if (fetched) {
                CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(mp4.size()));
                fetched_fwd.push_back({from, to});
                CHECK(t->feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
            }
            xc_track_info ti{};
            t->info(&ti);
            CHECK(ti.error == 0);
            CHECK(ti.bytes_resident <= (48ll << 20));
            if (ti.error != 0) break;
            if (t->orig.first_missing(target, target + 960) >= target + 960) {
                fwd_ready = true;
                break;
            }
            if (!fetched) {
                const uint64_t p = e.test_current_passes();
                wake_worker();
                e.test_wait_current_passes(p + 1, 40);
            }
        }
        if (!fwd_ready) std::printf("  R4 worker forward refetch failed (fetches=%zu)\n", fetched_fwd.size());
        CHECK(fwd_ready);
        bool fwd_refetched_frag1 = false;
        for (const auto& rg : fetched_fwd) {
            if (rg.first < static_cast<int64_t>(mp4.size()) && rg.second > moofs[1].first) fwd_refetched_frag1 = true;
        }
        CHECK(!fetched_fwd.empty() && fwd_refetched_frag1);
        CHECK(fetched_fwd.size() < 500);
        // Explicitly establish both compressed-byte and PCM eviction of the beginning before seeking back.
        bool frag0_bytes_evicted = false;
        bool pcm0_evicted = false;
        const auto ev_deadline = now() + std::chrono::seconds(10);
        while (now() < ev_deadline) {
            xc_track_info ti{};
            t->info(&ti);
            CHECK(ti.error == 0);
            CHECK(ti.bytes_resident <= (48ll << 20));
            uint8_t b0 = 0;
            frag0_bytes_evicted = t->read_bytes(ranges.front().first, &b0, 1) == 0;
            pcm0_evicted = t->orig.first_missing(0, 4800) < 4800;
            if (frag0_bytes_evicted && pcm0_evicted) break;
            const uint64_t p = e.test_current_passes();
            wake_worker();
            e.test_wait_current_passes(p + 1, 40);
        }
        if (!frag0_bytes_evicted || !pcm0_evicted) {
            xc_track_info ti{};
            t->info(&ti);
            std::printf("  R4 eviction not established bytes=%d pcm=%d resident=%lld err=%d\n",
                        frag0_bytes_evicted ? 1 : 0, pcm0_evicted ? 1 : 0, (long long)ti.bytes_resident,
                        (int)ti.error);
        }
        CHECK(frag0_bytes_evicted);
        CHECK(pcm0_evicted);
        // Seek back to zero: the worker must refetch fragment-zero ranges (not just any range).
        CHECK(e.seek(0) == XC_OK);
        std::vector<std::pair<int64_t, int64_t>> fetched_back;
        bool back_ready = false;
        const auto back_deadline = now() + std::chrono::seconds(15);
        while (now() < back_deadline && !back_ready) {
            int64_t from = 0, to = 0;
            const bool fetched = t->next_fetch(256 * 1024, &from, &to);
            if (fetched) {
                CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(mp4.size()));
                fetched_back.push_back({from, to});
                CHECK(t->feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
            }
            xc_track_info ti{};
            t->info(&ti);
            CHECK(ti.error == 0);
            CHECK(ti.bytes_resident <= (48ll << 20));
            if (ti.error != 0) break;
            if (t->orig.first_missing(0, 4800) >= 4800) {
                back_ready = true;
                break;
            }
            if (!fetched) {
                const uint64_t p = e.test_current_passes();
                wake_worker();
                e.test_wait_current_passes(p + 1, 40);
            }
        }
        if (!back_ready) std::printf("  R4 worker backward refetch failed (fetches=%zu)\n", fetched_back.size());
        CHECK(back_ready);
        bool back_refetched_frag0 = false;
        for (const auto& rg : fetched_back) {
            bool hits_frag0 = false;
            for (int i = 0; i < frag0_aus; ++i) {
                if (rg.first < ranges[static_cast<size_t>(i)].second &&
                    rg.second > ranges[static_cast<size_t>(i)].first) {
                    hits_frag0 = true;
                    break;
                }
            }
            if (hits_frag0) back_refetched_frag0 = true;
        }
        CHECK(!fetched_back.empty() && back_refetched_frag0);
        CHECK(fetched_back.size() < 500);
        e.stop();
    }
    // R9: coarse fragmented (44.1 kHz / timescale 1000, variable AU tick deltas) with a nonzero edit
    // base: cold hinted seek before prefix discovery, sequential decode and evicted seek agree.
    {
        RealFixtures& rf = real_fixtures();
        AacFixture f = rf.ok ? rf.f44_2 : synthetic_fixture(44100, 2, 60);
        const int64_t pres_movie_ticks = 40000;
        if (f.total_decode_frames < 10 * 1024 + 60000) {
            f = synthetic_fixture(44100, 2, 100);
        }
        f.trim_delay_ticks = 232;  // T(10) at 44.1 kHz / timescale 1000
        f.presentation_frames = pres_movie_ticks;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.media_timescale = 1000;
        o.use_elst = true;
        o.fragment_count = 24;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto mp4 = build_mp4(f, o, &ranges);
        auto moofs = top_level_boxes(mp4, "moof");
        CHECK(moofs.size() >= 20);
        (void)moofs;
        const int64_t seek = 19200;
        const int64_t len = 4800;
        auto read_ready = [&](Track& t, std::vector<int16_t>& out) -> bool {
            out.assign(static_cast<size_t>(len) * 2, 0);
            for (int64_t pos = seek; pos < seek + len;) {
                const int64_t n = std::min<int64_t>(960, seek + len - pos);
                if (!t.orig.read_if_ready(pos, n, out.data() + (pos - seek) * 2)) return false;
                pos += n;
            }
            return true;
        };
        std::vector<int16_t> seq_pcm;
        {
            auto sh = std::make_shared<Shared>();
            Track t(306, sh, static_cast<int64_t>(mp4.size()), 0, true);
            CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                for (int i = 0; i < 400; ++i) {
                    if (!t.decode_some(0, 48000ll * 60, 64, &ctx)) break;
                }
                xc_track_info ti{};
                t.info(&ti);
                if (ti.error != 0) std::printf("  R9 sequential decode err=%d ctx=%s\n", (int)ti.error, ctx.error().c_str());
                CHECK(ti.error == 0);
                CHECK(read_ready(t, seq_pcm));
            }
            sh->retirer.collect(~0ull, true);
        }
        // Cold hinted seek: only header bytes fed; next_fetch fills only the target fragment region.
        {
            ByteStore tmp(static_cast<int64_t>(mp4.size()));
            Mp4Index mi;
            RangeLog plog;
            bool hk = true;
            Need nn;
            CHECK(drive_mp4(tmp, mp4, [&](Need& n2) { return mi.parse(tmp, n2); }, 20000, 0, &plog, &hk) ==
                  ReadResult::Ready);
            auto sh = std::make_shared<Shared>();
            Track t(307, sh, static_cast<int64_t>(mp4.size()), 0, true);
            for (const auto& rg : plog.ranges) {
                CHECK(t.feed(rg.first, mp4.data() + rg.first, static_cast<size_t>(rg.second - rg.first)) == XC_OK);
            }
            t.set_role_position_and_bump(t.op_role(), seek);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                std::vector<std::pair<int64_t, int64_t>> fetched;
                bool done = false;
                for (int it = 0; it < 2000; ++it) {
                    if (t.orig.ready_run(seek, len) == len) { done = true; break; }
                    bool worked = t.decode_some(seek, seek + len, 64, &ctx);
                    if (!worked) {
                        int64_t from = 0, to = 0;
                        if (t.next_fetch(256 * 1024, &from, &to)) {
                            fetched.push_back({from, to});
                            CHECK(t.feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                            continue;
                        }
                        break;
                    }
                }
                xc_track_info ti{};
                t.info(&ti);
                if (!done || ti.error != 0) {
                    std::printf("  R9 cold hinted done=%d err=%d dur=%lld ctx=%s\n", done ? 1 : 0, (int)ti.error,
                                (long long)ti.duration_samples, ctx.error().c_str());
                }
                CHECK(done && ti.error == 0);
                std::vector<int16_t> cold_pcm;
                CHECK(read_ready(t, cold_pcm));
                // H1: physical top-level header verification may inspect preceding moof headers/body to prove
                // the first fragment, but no preceding AU payload may be fetched for a hint-resolved later one.
                for (const auto& rg : fetched) {
                    for (int i = 0; i < 20; ++i) {
                        CHECK(!(rg.first < ranges[i].second && rg.second > ranges[i].first));
                    }
                }
                if (rf.ok) {
                    double snr = snr_db_at(seq_pcm, 0, cold_pcm, 0, cold_pcm.size());
                    if (snr < 60.0) std::printf("  R9 cold hinted vs sequential SNR %.1f dB\n", snr);
                    CHECK(snr >= 60.0);
                } else {
                    CHECK(cold_pcm == seq_pcm);
                }
            }
            sh->retirer.collect(~0ull, true);
        }
        // Evicted seek on an already played track: drop PCM and compressed AU payloads, then refetch.
        {
            auto sh = std::make_shared<Shared>();
            Track t(308, sh, static_cast<int64_t>(mp4.size()), 0, true);
            CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                for (int i = 0; i < 400; ++i) {
                    if (!t.decode_some(0, 48000ll * 60, 64, &ctx)) break;
                }
                t.orig.evict_outside(0, 0, &sh->retirer, &sh->gen);
                sh->retirer.collect(~0ull, true);
                t.forget_bytes_for_test(ranges[0].first, ranges.back().second);
                t.set_role_position_and_bump(t.op_role(), seek);
                bool done = false;
                for (int it = 0; it < 2000; ++it) {
                    if (t.orig.ready_run(seek, len) == len) { done = true; break; }
                    bool worked = t.decode_some(seek, seek + len, 64, &ctx);
                    if (!worked) {
                        int64_t from = 0, to = 0;
                        if (t.next_fetch(256 * 1024, &from, &to)) {
                            CHECK(t.feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                            continue;
                        }
                        break;
                    }
                }
                xc_track_info ti{};
                t.info(&ti);
                CHECK(done && ti.error == 0);
                std::vector<int16_t> ev_pcm;
                CHECK(read_ready(t, ev_pcm));
                if (rf.ok) {
                    double snr = snr_db_at(seq_pcm, 0, ev_pcm, 0, ev_pcm.size());
                    if (snr < 60.0) std::printf("  R9 evicted seek vs sequential SNR %.1f dB\n", snr);
                    CHECK(snr >= 60.0);
                } else {
                    CHECK(ev_pcm == seq_pcm);
                }
            }
            sh->retirer.collect(~0ull, true);
        }
    }
}
#endif

// H11: zero/understated mvhd and sidx estimates must not become a hard ceiling or premature end while streaming.
static void test_aac_unproven_duration() {
    using namespace xc;
    using namespace testmedia;
    uint32_t mask = xc_decoder_mask();
    if ((mask & static_cast<uint32_t>(kDecoderMp4Lc)) == 0) {
        if (full_rig_required()) {
            std::printf("FAIL H11 unproven-duration gate (required full-rig MF LC unavailable)\n");
            CHECK(false);
        }
        skip_suite("H11 unproven-duration gate (MF LC unavailable)");
        return;
    }
    struct Variant {
        const char* name;
        bool sidx;
        bool zero_mvhd;
        bool understated_mvhd;
        bool sidx_understated;
    };
    Variant vars[5] = {
        {"mvhd-zero no-sidx", false, true, false, false},
        {"mvhd-zero sidx", true, true, false, false},
        {"mvhd-understated no-sidx", false, false, true, false},
        {"mvhd-understated sidx", true, false, true, false},
        {"sidx-understated", true, false, false, true},
    };
    const int aus_count = 12;
    const int64_t total = static_cast<int64_t>(aus_count) * 1024;  // no edit: full media length at EOF
    for (const auto& v : vars) {
        AacFixture f = synthetic_fixture(48000, 2, aus_count);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = v.sidx;
        o.use_elst = false;
        o.zero_mvhd_duration = v.zero_mvhd;
        o.understated_mvhd_duration = v.understated_mvhd;
        o.sidx_understated = v.sidx_understated;
        auto mp4 = build_mp4(f, o);
        auto sh = std::make_shared<Shared>();
        Track t(71, sh, static_cast<int64_t>(mp4.size()), 0, true);
        t.set_fetch_limit_ms(30000);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        // R12: provisional duration is reported when known; with no mvhd/mehd/sidx estimate, duration is
        // reported as unknown (0) separately from the internal PCM capacity bound.
        if (v.zero_mvhd) {
            if (v.sidx) CHECK(ti.duration_samples >= total);
            else CHECK(ti.duration_samples == 0);
        }
        MtaThreadScope mta_scope;
        CHECK(mta_scope.ok());
        if (!mta_scope.ok()) continue;
        DecoderContext ctx;
        for (int i = 0; i < 2000; ++i) {
            if (!t.decode_some(0, 48000ll * 60, 64, &ctx)) break;
        }
        t.info(&ti);
        if (ti.error != 0 || ti.duration_samples != total) {
            std::printf("  H11 %s error=%d end=%lld expected=%lld ctx=%s\n", v.name, (int)ti.error,
                        (long long)ti.duration_samples, (long long)total, ctx.error().c_str());
        }
        CHECK(ti.error == 0);
        CHECK(ti.duration_samples == total);
        CHECK(t.orig.first_missing(0, total) == total);
        const int64_t last_block = ((total - 1) / 960) * 960;
        CHECK(t.orig.ready_run(last_block, total - last_block) == total - last_block);
        sh->retirer.collect(~0ull, true);
    }
}
// W3-A fix 4 decode regressions: H5, H7 stalled padding, H12 pin lifetime, M5/M6 negotiation.
static void test_w3a_fix4_decode() {
    using namespace xc;
    using namespace testmedia;
    uint32_t mask = xc_decoder_mask();
    if ((mask & static_cast<uint32_t>(kDecoderMp4Lc)) == 0) {
        if (full_rig_required()) {
            std::printf("FAIL W3-A fix4 decode gates (required full-rig MF LC unavailable)\n");
            CHECK(false);
            return;
        }
        skip_suite("W3-A fix4 decode gates (MF LC unavailable)");
        return;
    }
    // H5: 44.1 kHz / timescale 1000 with both first tfdt and edit media_time = 232: presentation frame 0
    // must anchor to the same proven source AU, fill block 0 and terminate in bounded passes.
    {
        AacFixture f = synthetic_fixture(44100, 2, 48);
        f.trim_delay_ticks = 232;
        f.presentation_frames = 30000;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.use_elst = true;
        o.media_timescale = 1000;
        o.tfdt_bias = 232;
        o.fragment_count = 6;
        auto mp4 = build_mp4(f, o);
        auto sh = std::make_shared<Shared>();
        Track t(501, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        const int64_t dur = ti.duration_samples;
        CHECK(dur > 960);
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            DecoderContext ctx;
            int passes = 0;
            for (; passes < 80; ++passes) {
                if (t.orig.ready_run(0, 960) == 960) break;
                const bool worked = t.decode_some(0, dur, 64, &ctx);
                t.info(&ti);
                if (ti.error != 0) break;
                if (!worked) break;
            }
            t.info(&ti);
            if (ti.error != 0 || t.orig.ready_run(0, 960) != 960 || passes >= 80) {
                std::printf("  H5 anchor passes=%d err=%d block0=%lld ctx=%s\n", passes, (int)ti.error,
                            (long long)t.orig.ready_run(0, 960), ctx.error().c_str());
            }
            CHECK(ti.error == 0);
            CHECK(t.orig.ready_run(0, 960) == 960);
            CHECK(passes < 40);
        }
        sh->retirer.collect(~0ull, true);
    }
    // H7: deferred fragmented iTunSMPB with padding spanning complete mixer blocks after the candidate
    // end; while the final padding AU payload stalls, no PCM beyond the candidate end may be published.
    {
        AacFixture f = synthetic_fixture(48000, 2, 6);
        f.trim_delay_ticks = 128;
        f.presentation_frames = 2880;  // block aligned; padding = 6144 - 128 - 2880 = 3136 > 3 blocks
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.use_itun = true;
        o.frag_counts = {3, 3};
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto mp4 = build_mp4(f, o, &ranges);
        CHECK(ranges.size() == 6);
        if (ranges.size() == 6) {
            auto sh = std::make_shared<Shared>();
            Track t(502, sh, static_cast<int64_t>(mp4.size()), 0, true);
            const int64_t hole_a = ranges[5].first;
            const int64_t hole_b = ranges[5].second;
            CHECK(t.feed(0, mp4.data(), static_cast<size_t>(hole_a)) == XC_OK);
            if (hole_b < static_cast<int64_t>(mp4.size())) {
                CHECK(t.feed(hole_b, mp4.data() + hole_b, static_cast<size_t>(mp4.size() - hole_b)) == XC_OK);
            }
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.header_ready && ti.error == 0);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                for (int i = 0; i < 40; ++i) {
                    if (!t.decode_some(0, 6000, 64, &ctx)) break;
                    if (t.orig.first_missing(2880, 4800) != 2880) break;
                }
                t.info(&ti);
                CHECK(ti.error == 0);
                const int64_t miss = t.orig.first_missing(2880, 4800);
                if (miss != 2880 || t.orig.ready_run(2880, 960) != 0) {
                    std::printf("  H7 stall leaked padding: miss=%lld ready=%lld\n", (long long)miss,
                                (long long)t.orig.ready_run(2880, 960));
                }
                CHECK(miss == 2880);
                CHECK(t.orig.ready_run(2880, 960) == 0);  // tail block beyond candidate withheld
                // Supply the stalled last AU payload; EOF proves the tag and publishes exact 2,880 frames.
                CHECK(t.feed(hole_a, mp4.data() + hole_a, static_cast<size_t>(hole_b - hole_a)) == XC_OK);
                bool done = false;
                for (int i = 0; i < 80; ++i) {
                    t.decode_some(0, 12000, 64, &ctx);
                    t.info(&ti);
                    if (ti.error != 0) break;
                    if (t.orig.ready_run(0, 2880) == 2880 && ti.duration_samples == 2880) {
                        done = true;
                        break;
                    }
                }
                t.info(&ti);
                if (!done) std::printf("  H7 finish done=%d err=%d dur=%lld ready=%lld\n", done ? 1 : 0,
                                       (int)ti.error, (long long)ti.duration_samples,
                                       (long long)t.orig.ready_run(0, 2880));
                CHECK(ti.error == 0);
                CHECK(ti.duration_samples == 2880);
                CHECK(t.orig.ready_run(0, 2880) == 2880);
            }
            sh->retirer.collect(~0ull, true);
        }
    }
    // H12: fetch/header pin survives a no-work worker pass + eviction; next_fetch must not re-request the
    // already resident read-ahead header bytes.
    {
        AacFixture f = synthetic_fixture(48000, 2, 4400);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts = {4219, 181};
        o.between_fragment_padding = 49ll * 1024 * 1024;
        auto mp4 = build_mp4(f, o);
        auto moofs = top_level_boxes(mp4, "moof");
        auto frees = top_level_boxes(mp4, "free");
        CHECK(moofs.size() == 2 && !frees.empty());
        if (moofs.size() == 2 && !frees.empty()) {
            const int64_t frag0_end = frees[0].first;
            auto sh = std::make_shared<Shared>();
            Track t(503, sh, static_cast<int64_t>(mp4.size()), 0, true);
            CHECK(t.feed(0, mp4.data(), static_cast<size_t>(frag0_end)) == XC_OK);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.header_ready && ti.error == 0);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                CHECK(t.decode_some(0, 48000, 64, &ctx));
                std::vector<int16_t> zeros(480000 * 2, 0);
                for (int i = 0; i < 6; ++i) {
                    t.orig.write(static_cast<int64_t>(i) * 480000, zeros.data(), 480000);
                }
                CHECK(t.orig.first_missing(0, 48000LL * 60) == 48000LL * 60);
                t.set_role_position_and_bump(t.op_role(), 0);
                int64_t b_from = -1, b_to = -1;
                for (int tries = 0; tries < 12; ++tries) {
                    int64_t from = 0, to = 0;
                    if (!t.next_fetch(64 * 1024, &from, &to)) break;
                    CHECK(t.feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                    if (from == moofs[1].first) {
                        b_from = from;
                        b_to = to;
                        break;
                    }
                }
                if (b_from < 0) std::printf("  H12 never reached B header request\n");
                CHECK(b_from == moofs[1].first && b_to > b_from);
                // Worker wakes with 60 s PCM already ready: no work; its pin clear must not touch fetch pin.
                const bool worker_worked = t.decode_some(0, 48000LL * 60, 1, &ctx);
                CHECK(!worker_worked);
                t.evict(0);
                uint8_t chk[8] = {};
                if (b_from >= 0) CHECK(t.read_bytes(b_from, chk, 8) == 8);
                int64_t nf = 0, nt = 0;
                const bool more = t.next_fetch(64 * 1024, &nf, &nt);
                CHECK(more);
                if (more && b_from >= 0) {
                    if (nf < b_to) std::printf("  H12 refetched header bytes: nf=%lld bto=%lld\n", (long long)nf,
                                               (long long)b_to);
                    CHECK(nf >= b_to);
                }
                t.info(&ti);
                CHECK(ti.error == 0);
            }
            sh->retirer.collect(~0ull, true);
        }
    }
    // H5: 44.1 kHz / timescale 1000, physical first tfdt=0 and edit origin=232. A cold seek at frame
    // 4,800 selects AU10 (tick 232) without ever proving it as the first physical AU; the decoder must
    // not re-infer the edit origin from that first submitted AU. Continuous, cold hinted and repeated
    // seeks must produce identical non-silent PCM around frame 4,800.
    {
        RealFixtures& rf = real_fixtures();
        AacFixture f = rf.ok ? rf.f44_2 : synthetic_fixture(44100, 2, 120);
        f.trim_delay_ticks = 232;
        f.presentation_frames = 30000;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.use_elst = true;
        o.media_timescale = 1000;
        o.fragment_count = 24;
        auto mp4 = build_mp4(f, o);
        const int64_t seek = 4800;
        const int64_t len = 4800;
        auto read_ready = [&](Track& t, std::vector<int16_t>& out) -> bool {
            out.assign(static_cast<size_t>(len) * 2, 0);
            for (int64_t pos = seek; pos < seek + len;) {
                const int64_t n = std::min<int64_t>(960, seek + len - pos);
                if (!t.orig.read_if_ready(pos, n, out.data() + (pos - seek) * 2)) return false;
                pos += n;
            }
            return true;
        };
        std::vector<int16_t> seq_pcm;
        {
            auto sh = std::make_shared<Shared>();
            Track t(510, sh, static_cast<int64_t>(mp4.size()), 0, true);
            CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                for (int i = 0; i < 2000; ++i) {
                    if (t.orig.ready_run(seek, len) == len) break;
                    if (!t.decode_some(0, seek + len, 64, &ctx)) break;
                }
                xc_track_info ti{};
                t.info(&ti);
                CHECK(ti.error == 0);
                CHECK(read_ready(t, seq_pcm));
                if (rf.ok) {
                    bool nz = false;
                    for (int16_t v : seq_pcm) if (v != 0) { nz = true; break; }
                    CHECK(nz);
                }
            }
            sh->retirer.collect(~0ull, true);
        }
        // Cold hinted seek: only header bytes are fed initially.
        {
            ByteStore tmp(static_cast<int64_t>(mp4.size()));
            Mp4Index mi;
            RangeLog plog;
            bool hk = true;
            Need nn;
            CHECK(drive_mp4(tmp, mp4, [&](Need& n2) { return mi.parse(tmp, n2); }, 20000, 0, &plog, &hk) ==
                  ReadResult::Ready);
            auto sh = std::make_shared<Shared>();
            Track t(511, sh, static_cast<int64_t>(mp4.size()), 0, true);
            for (const auto& rg : plog.ranges) {
                CHECK(t.feed(rg.first, mp4.data() + rg.first, static_cast<size_t>(rg.second - rg.first)) == XC_OK);
            }
            t.set_role_position_and_bump(t.op_role(), seek);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                std::vector<int16_t> cold_pcm;
                bool done = false;
                for (int it = 0; it < 4000; ++it) {
                    xc_track_info ti{};
                    t.info(&ti);
                    if (ti.error != 0) break;
                    if (t.orig.ready_run(seek, len) == len) {
                        done = true;
                        break;
                    }
                    const bool worked = t.decode_some(seek, seek + len, 64, &ctx);
                    if (worked) continue;
                    int64_t from = 0, to = 0;
                    if (t.next_fetch(256 * 1024, &from, &to)) {
                        CHECK(t.feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                        continue;
                    }
                    break;
                }
                xc_track_info ti{};
                t.info(&ti);
                if (!done || ti.error != 0) {
                    std::printf("  H5 cold hinted done=%d err=%d ctx=%s\n", done ? 1 : 0, (int)ti.error,
                                ctx.error().c_str());
                }
                CHECK(done && ti.error == 0);
                CHECK(read_ready(t, cold_pcm));
                if (rf.ok) {
                    const double snr = snr_db_at(seq_pcm, 0, cold_pcm, 0, cold_pcm.size());
                    if (snr < 60.0) std::printf("  H5 cold vs continuous SNR %.1f dB\n", snr);
                    CHECK(snr >= 60.0);
                } else {
                    CHECK(cold_pcm == seq_pcm);
                }
            }
            sh->retirer.collect(~0ull, true);
        }
        // Repeated seek: clear PCM and compressed bytes, then relocate/reset at the same frame twice.
        {
            auto sh = std::make_shared<Shared>();
            Track t(512, sh, static_cast<int64_t>(mp4.size()), 0, true);
            CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
            t.set_role_position_and_bump(t.op_role(), seek);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                for (int pass = 0; pass < 2; ++pass) {
                    if (pass == 1) {
                        t.orig.evict_outside(0, 0, &sh->retirer, &sh->gen);
                        sh->retirer.collect(~0ull, true);
                        t.forget_bytes_for_test(0, static_cast<int64_t>(mp4.size()));
                    }
                    bool done = false;
                    for (int it = 0; it < 4000; ++it) {
                        xc_track_info ti{};
                        t.info(&ti);
                        if (ti.error != 0) break;
                        if (t.orig.ready_run(seek, len) == len) {
                            done = true;
                            break;
                        }
                        const bool worked = t.decode_some(seek, seek + len, 64, &ctx);
                        if (worked) continue;
                        int64_t from = 0, to = 0;
                        if (t.next_fetch(256 * 1024, &from, &to)) {
                            CHECK(t.feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                            continue;
                        }
                        break;
                    }
                    xc_track_info ti{};
                    t.info(&ti);
                    CHECK(done && ti.error == 0);
                    std::vector<int16_t> rep_pcm;
                    CHECK(read_ready(t, rep_pcm));
                    if (rf.ok) {
                        const double snr = snr_db_at(seq_pcm, 0, rep_pcm, 0, rep_pcm.size());
                        if (snr < 60.0) std::printf("  H5 repeated seek pass=%d SNR %.1f dB\n", pass, snr);
                        CHECK(snr >= 60.0);
                    } else {
                        CHECK(rep_pcm == seq_pcm);
                    }
                }
            }
            sh->retirer.collect(~0ull, true);
        }
    }
    // H6/H7: 44.1 kHz resampling endpoint parity: fragmented drain rounds the proven source length to 48 kHz
    // frames exactly like probe/validate_all (10 AUs = 11145.578 -> 11146; 2-AU deferred zero-padding tag
    // delay 128 / original 1920 = 2090, not floor 2089).
    {
        auto decode_expect = [&](const std::vector<uint8_t>& mp4, int64_t expected, const char* name) {
            auto sh = std::make_shared<Shared>();
            Track t(520, sh, static_cast<int64_t>(mp4.size()), 0, true);
            CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                bool done = false;
                for (int i = 0; i < 1000; ++i) {
                    const bool worked = t.decode_some(0, 48000ll * 60, 64, &ctx);
                    xc_track_info ti{};
                    t.info(&ti);
                    if (ti.error != 0) {
                        std::printf("  %s decode error=%d ctx=%s\n", name, (int)ti.error, ctx.error().c_str());
                        break;
                    }
                    if (ti.duration_samples == expected && t.orig.first_missing(0, expected) == expected) {
                        done = true;
                        break;
                    }
                    if (!worked) break;
                }
                xc_track_info ti{};
                t.info(&ti);
                if (!done) std::printf("  %s done=%d err=%d dur=%lld expected=%lld\n", name, done ? 1 : 0,
                                       (int)ti.error, (long long)ti.duration_samples, (long long)expected);
                CHECK(done && ti.error == 0);
                CHECK(ti.duration_samples == expected);
            }
            sh->retirer.collect(~0ull, true);
        };
        {
            AacFixture pf = synthetic_fixture(44100, 2, 10);
            Mp4Options po;
            po.fragmented = true;
            po.with_sidx = false;
            po.use_elst = false;
            po.zero_mvhd_duration = true;
            po.fragment_count = 2;
            auto bytes = build_mp4(pf, po);
            decode_expect(bytes, 11146, "H6 plain 44.1k 10AU");
        }
        {
            AacFixture tf = synthetic_fixture(44100, 2, 2);
            tf.trim_delay_ticks = 128;
            tf.presentation_frames = 1920;  // pad = 2048 - 128 - 1920 = 0
            Mp4Options to;
            to.fragmented = true;
            to.with_sidx = false;
            to.use_elst = false;
            to.use_itun = true;
            to.fragment_count = 2;
            auto bytes = build_mp4(tf, to);
            decode_expect(bytes, 2090, "H6 tagged 44.1k 2AU");
        }
    }
    // H6/H7: cold hinted seeks directly into final fragment C of three fragments A/B/C with deferred
    // iTunSMPB whose preroll lies entirely in C. The complete physical sample total (A+B+C) must be
    // validated before committing the tag, across sparse metadata NeedBytes; valid tag succeeds,
    // inconsistent tag fails as format error.
    {
        AacFixture f = synthetic_fixture(48000, 2, 16);
        f.trim_delay_ticks = 128;
        f.presentation_frames = 16000;  // pad = 16384 - 128 - 16000 = 256
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.use_elst = false;
        o.use_itun = true;
        o.media_timescale = 1000;
        o.frag_counts = {4, 4, 8};
        auto valid = build_mp4(f, o);
        auto bad_bytes = [&]() {
            AacFixture bad = f;
            Mp4Options bo = o;
            bo.itun_understated = true;
            return build_mp4(bad, bo);
        }();
        auto check_cold = [&](const std::vector<uint8_t>& mp4, bool expect_ok) {
            ByteStore tmp(static_cast<int64_t>(mp4.size()));
            Mp4Index mi;
            RangeLog plog;
            bool hk = true;
            Need nn;
            CHECK(drive_mp4(tmp, mp4, [&](Need& n2) { return mi.parse(tmp, n2); }, 20000, 0, &plog, &hk) ==
                  ReadResult::Ready);
            auto sh = std::make_shared<Shared>();
            Track t(530, sh, static_cast<int64_t>(mp4.size()), 0, true);
            for (const auto& rg : plog.ranges) {
                CHECK(t.feed(rg.first, mp4.data() + rg.first, static_cast<size_t>(rg.second - rg.first)) == XC_OK);
            }
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.header_ready && ti.error == 0);
            const int64_t seek = 15000;
            t.set_role_position_and_bump(t.op_role(), seek);
            MtaThreadScope mta;
            CHECK(mta.ok());
            if (mta.ok()) {
                DecoderContext ctx;
                bool done = false;
                int err = 0;
                for (int it = 0; it < 6000; ++it) {
                    t.info(&ti);
                    err = ti.error;
                    if (err != 0) break;
                    if (expect_ok && ti.duration_samples == 16000 && t.orig.ready_run(seek, 960) == 960) {
                        done = true;
                        break;
                    }
                    const bool worked = t.decode_some(seek, t.end_samples.load(std::memory_order_relaxed), 64, &ctx);
                    t.info(&ti);
                    err = ti.error;
                    if (err != 0) break;
                    if (expect_ok && ti.duration_samples == 16000 && t.orig.ready_run(seek, 960) == 960) {
                        done = true;
                        break;
                    }
                    if (worked) continue;
                    int64_t from = 0, to = 0;
                    if (t.next_fetch(256 * 1024, &from, &to)) {
                        CHECK(t.feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                        continue;
                    }
                    break;
                }
                t.info(&ti);
                if (expect_ok) {
                    if (!done || ti.error != 0) {
                        std::printf("  H6 cold valid done=%d err=%d dur=%lld\n", done ? 1 : 0, (int)ti.error,
                                    (long long)ti.duration_samples);
                    }
                    CHECK(done && ti.error == 0);
                    CHECK(ti.duration_samples == 16000);
                } else {
                    CHECK(ti.error == XC_ERR_FORMAT);
                }
            }
            sh->retirer.collect(~0ull, true);
        };
        check_cold(valid, true);
        check_cold(bad_bytes, false);
    }
    // M5: negotiation failures (enumeration / SetInputType / SetOutputType, initial and renegotiation)
    // preserve runtime error categories; reset hook clears every one-shot.
    {
        AacFixture fx = synthetic_fixture(48000, 2, 4);
        AacConfig cfg;
        cfg.sample_rate = 48000;
        cfg.channels = 2;
        cfg.asc_len = static_cast<uint32_t>(fx.asc.size());
        std::memcpy(cfg.asc, fx.asc.data(), fx.asc.size());
        MtaThreadScope mta;
        CHECK(mta.ok());
        if (mta.ok()) {
            // Initial setup failures.
            for (int which = 0; which < 4; ++which) {
                {
                    DecoderContext ctx;
                    std::string err;
                    if (which == 0) aac_test_set_enum_output_failure(static_cast<int64_t>(E_OUTOFMEMORY));
                    else if (which == 1) aac_test_set_input_type_failure(static_cast<int64_t>(MF_E_SHUTDOWN));
                    else if (which == 2) aac_test_set_output_type_failure(static_cast<int64_t>(E_OUTOFMEMORY));
                    else aac_test_set_negotiated_attr_failure(static_cast<int64_t>(E_OUTOFMEMORY));
                    const bool configured = ctx.configure(cfg, 0, 48000, 0, &err);
                    CHECK(configured);
                    std::vector<int16_t> pcm;
                    int64_t start = 0;
                    bool got = false;
                    const bool ok = ctx.decode_au(fx.aus[0].data(), static_cast<uint32_t>(fx.aus[0].size()),
                                                  0, 1024, 48000, 0, pcm, &start, &got);
                    CHECK(!ok);
                    CHECK(ctx.error_kind() == DecoderErrorKind::Runtime);
                    aac_test_reset_hooks();
                }
                CHECK(aac_test_active_transforms() == 0);
                CHECK(aac_test_active_samples() == 0);
                CHECK(aac_test_active_buffers() == 0);
                CHECK(aac_test_lease_count() == 0);
            }
            // Renegotiation failures: decode a first AU successfully (initial negotiation), THEN arm the
            // ProcessOutput stream-change status and negotiation/attribute failure, then decode a second AU.
            // Assert the real MF_E_TRANSFORM_STREAM_CHANGE branch was consumed and cleanup completed.
            for (int which = 0; which < 3; ++which) {
                {
                    DecoderContext ctx;
                    std::string err;
                    CHECK(ctx.configure(cfg, 0, 48000, 0, &err));
                    std::vector<int16_t> pcm;
                    int64_t start = 0;
                    bool got = false;
                    const bool first_ok =
                        ctx.decode_au(fx.aus[0].data(), static_cast<uint32_t>(fx.aus[0].size()), 0, 1024, 48000, 0,
                                      pcm, &start, &got);
                    CHECK(first_ok);
                    CHECK(aac_test_active_transforms() == 1);
                    CHECK(aac_test_lease_count() == 1);
                    aac_test_reset_hooks();
                    const int before = aac_test_stream_change_branch_count();
                    aac_test_set_process_output_failure(static_cast<int64_t>(0xC00D6D61LL));  // STREAM_CHANGE
                    if (which == 0) aac_test_set_output_type_failure(static_cast<int64_t>(E_OUTOFMEMORY));
                    else if (which == 1) aac_test_set_enum_output_failure(static_cast<int64_t>(MF_E_SHUTDOWN));
                    else aac_test_set_negotiated_attr_failure(static_cast<int64_t>(E_OUTOFMEMORY));
                    pcm.clear();
                    start = 0;
                    got = false;
                    const bool ok =
                        ctx.decode_au(fx.aus[1].data(), static_cast<uint32_t>(fx.aus[1].size()), 1024, 1024, 48000,
                                      1024, pcm, &start, &got);
                    CHECK(!ok);
                    CHECK(ctx.error_kind() == DecoderErrorKind::Runtime);
                    CHECK(aac_test_stream_change_branch_count() == before + 1);
                    aac_test_reset_hooks();
                    CHECK(aac_test_stream_change_branch_count() == 0);
                }
                CHECK(aac_test_active_transforms() == 0);
                CHECK(aac_test_active_samples() == 0);
                CHECK(aac_test_active_buffers() == 0);
                CHECK(aac_test_lease_count() == 0);
            }
            // Reset clears hooks: a fresh context configures and decodes normally afterwards.
            {
                DecoderContext ctx;
                std::string err;
                CHECK(ctx.configure(cfg, 0, 48000, 0, &err));
                std::vector<int16_t> pcm;
                int64_t start = 0;
                bool got = false;
                CHECK(ctx.decode_au(fx.aus[0].data(), static_cast<uint32_t>(fx.aus[0].size()), 0, 1024, 48000,
                                    0, pcm, &start, &got));
            }
            CHECK(aac_test_active_transforms() == 0);
            CHECK(aac_test_lease_count() == 0);
            CHECK(aac_test_active_samples() == 0);
            CHECK(aac_test_active_buffers() == 0);
        }
    }
}
#else
static void test_w3a_fix3_decode() { report_skip_or_fail_suite("W3-A fix3 decode gates (non-Windows)"); }
static void test_w3a_fix4_decode() { report_skip_or_fail_suite("W3-A fix4 decode gates (non-Windows)"); }
static void test_aac_long_edit_preload() { report_skip_or_fail_suite("H10 long-edit resource gate (non-Windows)"); }
static void test_aac_unproven_duration() { report_skip_or_fail_suite("H11 unproven-duration gate (non-Windows)"); }
static void test_aac_fix2_decode() { report_skip_or_fail_suite("W3-A fix2 decode gates (non-Windows)"); }
#endif
static void test_opus_aac_handoff() {
#if defined(_WIN32)
    using namespace xc;
    using namespace testmedia;
    RealFixtures& rf = real_fixtures();
    if (!rf.ok || (xc_decoder_mask() & static_cast<uint32_t>(kDecoderMp4Lc)) == 0) {
        if (full_rig_required()) {
            CHECK(rf.ok);
            CHECK((xc_decoder_mask() & static_cast<uint32_t>(kDecoderMp4Lc)) != 0);
        }
        skip_suite("Opus/AAC handoff gate (real-LC unavailable)");
        return;
    }
    const AacFixture& f = rf.f48_2;
    auto aac_bytes = build_mp4(f, Mp4Options{});
    auto webm_bytes = tone_webm();
    for (int order = 0; order < 2; ++order) {
        const bool opus_first = order == 0;
        for (int eq_mode = 0; eq_mode < 2; ++eq_mode) {
            {
                Engine e(48000, 0);
                auto a = std::make_shared<Track>(e.next_track_id(), e.shared(),
                                                 static_cast<int64_t>(webm_bytes.size()), 0);
                auto b = std::make_shared<Track>(e.next_track_id(), e.shared(),
                                                 static_cast<int64_t>(aac_bytes.size()), 0, true);
                CHECK(a->feed(0, webm_bytes.data(), webm_bytes.size()) == XC_OK);
                CHECK(b->feed(0, aac_bytes.data(), aac_bytes.size()) == XC_OK);
                auto first = opus_first ? a : b;
                auto second = opus_first ? b : a;
                e.set_track(first, 0);
                e.set_next(second);
                if (eq_mode == 1) {
                    std::vector<float> taps(64, 0.f);
                    taps[0] = 0.75f;
                    taps[1] = 0.125f;
                    CHECK(e.set_eq_ir(taps.data(), 64) == XC_OK);
                } else {
                    CHECK(e.set_eq_ir(nullptr, 0) == XC_OK);
                }
                e.play(0);
                for (int i = 0; i < 3000; ++i) {
                    xc_track_info ia{}, ib{};
                    first->info(&ia);
                    second->info(&ib);
                    const bool a_ready = ia.duration_samples > 0 && ia.error == 0 &&
                                         first->orig.first_missing(0, ia.duration_samples) == ia.duration_samples;
                    const bool b_ready = ib.duration_samples > 0 && ib.error == 0 &&
                                         second->orig.first_missing(0, ib.duration_samples) == ib.duration_samples;
                    if (a_ready && b_ready) break;
                    std::this_thread::sleep_for(std::chrono::milliseconds(2));
                }
                {
                    xc_track_info ia{}, ib{};
                    first->info(&ia);
                    second->info(&ib);
                    CHECK(ia.duration_samples > 0 && ia.error == 0 &&
                          first->orig.first_missing(0, ia.duration_samples) == ia.duration_samples);
                    CHECK(ib.duration_samples > 0 && ib.error == 0 &&
                          second->orig.first_missing(0, ib.duration_samples) == ib.duration_samples);
                }
                xc_engine_status st0{};
                e.status(&st0);
                std::vector<float> out(2 * 960);
                int changed = 0, ended = 0;
                int64_t changed_id = 0, ended_id = 0;
                bool paused = false;
                int audible_blocks = 0;
                int post_change_audible = 0;
                const int blocks_after_change_to_check = 8;
                int blocks_since_change = -1;
                float max_peak = 0.f;
                for (int block = 0; block < 8000 && ended == 0; ++block) {
                    e.render(out.data(), 960);
                    float peak = 0.f;
                    int nz = 0;
                    for (float v : out) {
                        peak = std::max(peak, std::fabs(v));
                        if (std::fabs(v) > 1e-5f) ++nz;
                    }
                    max_peak = std::max(max_peak, peak);
                    if (nz > 100) ++audible_blocks;
                    if (blocks_since_change >= 0 && blocks_since_change < blocks_after_change_to_check) {
                        if (nz > 100) ++post_change_audible;
                        ++blocks_since_change;
                    }
                    xc_event ev{};
                    while (e.poll_event(&ev)) {
                        if (ev.type == XC_EV_TRACK_CHANGED) {
                            ++changed;
                            changed_id = ev.track_id;
                            blocks_since_change = 0;
                        } else if (ev.type == XC_EV_TRACK_ENDED) {
                            ++ended;
                            ended_id = ev.track_id;
                        }
                    }
                    if (changed == 1 && !paused) {
                        paused = true;
                        e.pause(0);
                        e.render(out.data(), 960);  // paused render must not crash
                        e.play(0);
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                if (changed != 1 || ended != 1) {
                    xc_engine_status st{};
                    e.status(&st);
                    std::printf("  handoff order=%d eq=%d changed=%d ended=%d state=%d buffering=%d cursor=%lld und=%lld\n",
                                order, eq_mode, changed, ended, st.state, st.buffering, (long long)st.cursor,
                                (long long)st.underruns);
                }
                xc_engine_status st{};
                e.status(&st);
                CHECK(changed == 1);
                CHECK(ended == 1);
                CHECK(changed_id == second->id);
                CHECK(ended_id == second->id);
                if (audible_blocks <= 700) {
                    std::printf("  handoff unexpected silence order=%d eq=%d audible=%d maxPeak=%f\n", order, eq_mode,
                                audible_blocks, max_peak);
                }
                CHECK(audible_blocks > 700);
                CHECK(max_peak > 0.02f);
                CHECK(post_change_audible >= 4);
                if (st.underruns > st0.underruns) {
                    std::printf("  handoff underruns order=%d eq=%d before=%lld after=%lld\n", order, eq_mode,
                                (long long)st0.underruns, (long long)st.underruns);
                }
                // Bypass: no starvation during continuous playback. Active EQ: only the bounded FIR handoff
                // pipeline ramp may count, never continuous underruns through the track boundary.
                CHECK(st.underruns <= st0.underruns + (eq_mode == 0 ? 0 : 24));
                // Stale tail after TRACK_ENDED must render silence (EQ FIR drain may decay over a bounded tail).
                float end_peak = 0.f;
                int tail_blocks = 0;
                for (; tail_blocks < 64; ++tail_blocks) {
                    e.render(out.data(), 960);
                    end_peak = 0.f;
                    for (float v : out) end_peak = std::max(end_peak, std::fabs(v));
                    if (end_peak <= 1e-4f) break;
                }
                if (tail_blocks > 0) {
                    std::printf("  handoff end tail order=%d eq=%d blocks=%d peak=%f\n", order, eq_mode, tail_blocks,
                                end_peak);
                }
                CHECK(end_peak <= 1e-4f && (eq_mode == 0 ? tail_blocks == 0 : tail_blocks <= 64));
                e.stop();
            }
            CHECK(aac_test_com_count() == 0);
            CHECK(aac_test_lease_count() == 0);
            CHECK(aac_test_mf_module_loaded() == 0);
            CHECK(aac_test_active_transforms() == 0);
            CHECK(aac_test_active_samples() == 0);
            CHECK(aac_test_active_buffers() == 0);
        }
    }
#else
    report_skip_or_fail_suite("Opus/AAC handoff gate (non-Windows)");
#endif
}

// W3-A fix 3 track-level ingress/retention/long-origin tests (portable: no MF decode needed).
static void test_w3a_fix3_track() {
    using namespace xc;
    using namespace testmedia;
    // R5: pre-sniff ingress budget, invalid offset/length rejection, unfinishable tiny file.
    {
        auto sh = std::make_shared<Shared>();
        const int64_t P = ByteStore::kPage;
        const int64_t big_len = 60ll * 1024 * 1024;
        Track t(201, sh, big_len, 0, true);
        uint8_t filler[4] = {0xDE, 0xAD, 0xBE, 0xEF};
        for (int page = 1; page <= 193; ++page) {
            CHECK(t.feed(static_cast<int64_t>(page) * P, filler, sizeof(filler)) == XC_OK);
        }
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.error == 0 && ti.bytes_resident <= (48ll << 20));
        CHECK(ti.bytes_resident == 0);  // far pages not allocated before the sniff prefix
        // Keep the prefix once magic bytes are fed at zero (valid MP4 ftyp-ish prefix).
        const AacFixture& f = parser_fixture();
        auto mp4 = build_mp4(f, Mp4Options{});
        CHECK(t.feed(0, mp4.data(), 8) == XC_OK);
        t.info(&ti);
        CHECK(ti.error == 0 && ti.bytes_resident >= 8 && ti.bytes_resident <= (48ll << 20));
        uint8_t back[8] = {};
        CHECK(t.read_bytes(0, back, 8) == 8 && std::memcmp(back, mp4.data(), 8) == 0);
        // Invalid offsets/lengths rejected before arithmetic.
        CHECK(t.feed(-1, filler, 4) == XC_ERR_ARG);
        CHECK(t.feed(big_len, filler, 1) == XC_ERR_ARG);
        CHECK(t.feed(big_len - 1, filler, 2) == XC_ERR_ARG);
        CHECK(t.feed(0, nullptr, 4) == XC_ERR_ARG);
        // A large single feed is chunk-bounded and diagnosed early (garbage magic -> format failure).
        Track tg(202, sh, big_len, 0, true);
        std::vector<uint8_t> junk(2 * 1024 * 1024, 0x11);
        CHECK(tg.feed(0, junk.data(), junk.size()) == XC_ERR_FORMAT);
        xc_track_info tj{};
        tg.info(&tj);
        CHECK(tj.error == XC_ERR_FORMAT && tj.bytes_resident <= (48ll << 20));
        // Fully supplied 1-3 byte file is a typed format failure, not a stalled no-hole stream.
        for (int tiny = 1; tiny <= 3; ++tiny) {
            Track tt(210 + tiny, sh, tiny, 0, true);
            uint8_t b[3] = {1, 2, 3};
            CHECK(tt.feed(0, b, static_cast<size_t>(tiny)) == XC_ERR_FORMAT);
            xc_track_info tti{};
            tt.info(&tti);
            CHECK(tti.error == XC_ERR_FORMAT);
            int64_t fr = 0, to = 0;
            CHECK(!tt.next_fetch(4096, &fr, &to));
        }
    }
    // R12: zero-mvhd/no-sidx fixture with no per-sample trun fields sizes capacity from a proven AU
    // bound and reports unknown duration separately from capacity (4-byte silent mono 44.1 kHz AUs).
    {
        AacFixture mono = synthetic_fixture(44100, 1, 2000);
        CHECK(mono.aus[0].size() == 4);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.use_itun = false;
        o.zero_mvhd_duration = true;
        o.implicit_default_samples = true;
        o.trex_default_size = 4;
        o.fragment_count = 1;
        auto mp4 = build_mp4(mono, o);
        auto sh = std::make_shared<Shared>();
        Track t(203, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        CHECK(ti.duration_samples == 0);  // unknown duration, not capacity
        const int64_t needed = static_cast<int64_t>(
            (static_cast<long double>(2000) * 1024.0L * 48000.0L) / 44100.0L);
        CHECK(t.orig.capacity() >= needed);
        CHECK(t.orig.capacity() > 500000);
    }
    // R13: long-origin edit (30 min discarded prefix) at frame 0 with 30 s preload limit only fetches the
    // bounded media preroll near the edit origin, not the discarded prefix payload.
    {
        const int64_t long_aus = 168750;
        AacFixture f;
        f.rate = 48000;
        f.channels = 2;
        f.asc = synthetic_fixture(48000, 2, 1).asc;
        f.aus.assign(static_cast<size_t>(long_aus), synthetic_fixture(48000, 2, 1).aus[0]);
        f.total_decode_frames = long_aus * 1024;
        f.trim_delay_ticks = 1800LL * 48000;  // 30 minutes
        f.presentation_frames = 5 * 48000 + 137;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = true;
        o.fragment_count = 1;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto mp4 = build_mp4(f, o, &ranges);
        auto sh = std::make_shared<Shared>();
        Track t(204, sh, static_cast<int64_t>(mp4.size()), 0, true);
        t.set_fetch_limit_ms(30000);
        int64_t fed = 0;
        int steps = 0;
        bool prefix_payload_fetched = false;
        const int64_t mdat_payload_begin = ranges.front().first;
        const int64_t prefix_guard_end = mdat_payload_begin + 100000;  // far before the 30-min edit origin
        for (; steps < 20000; ++steps) {
            int64_t from = 0, to = 0;
            if (!t.next_fetch(128 * 1024, &from, &to)) break;
            CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(mp4.size()) &&
                  to - from <= 128 * 1024);
            if (from < prefix_guard_end && to > mdat_payload_begin) prefix_payload_fetched = true;
            CHECK(t.feed(from, mp4.data() + from, static_cast<size_t>(to - from)) == XC_OK);
            fed += to - from;
        }
        CHECK(steps < 20000);
        xc_track_info ti{};
        t.info(&ti);
        if (!(ti.header_ready && ti.error == 0) || prefix_payload_fetched || fed >= 2ll * 1024 * 1024) {
            std::printf("  R13 long-origin ready=%d err=%d prefix_fetched=%d fed=%lld file=%zu\n",
                        (int)ti.header_ready, (int)ti.error, prefix_payload_fetched ? 1 : 0, (long long)fed,
                        mp4.size());
        }
        CHECK(ti.header_ready && ti.error == 0);
        CHECK(ti.duration_samples >= 5 * 48000 + 137 && ti.duration_samples <= 5 * 48000 + 137 + 960);
        CHECK(!prefix_payload_fetched);
        CHECK(fed < 2ll * 1024 * 1024);
        CHECK(ti.bytes_resident < 2ll * 1024 * 1024);
    }
}

// W3-A fix 3 parser/integrity/work-quota regressions (R1-R3, R6-R10, R26, R28).
static void test_w3a_fix3_parser() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = parser_fixture();

    // R1: repeated preroll lookup at tick 0 (with/without hints, split payload feeds, seek back to zero).
    for (int hints = 0; hints < 2; ++hints) {
        AacFixture tf = f;
        tf.trim_delay_ticks = 2048;
        tf.presentation_frames = tf.total_decode_frames - 2048 - 333;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = hints != 0;
        o.use_elst = true;
        o.tfdt_bias = 2048;
        o.fragment_count = 3;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(tf, o, &ranges);
        ByteStore store(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        bool hole = true;
        ReadResult r = drive_mp4(store, bytes, [&](Need& n) { return idx.parse(store, n); }, 200000, 7, nullptr,
                                 &hole);
        CHECK(r == ReadResult::Ready && hole);
        AccessUnit au;
        for (int rep = 0; rep < 2; ++rep) {
            hole = true;
            r = drive_mp4(store, bytes, [&](Need& n) { return idx.locate_media_tick(store, 0, au, n); }, 500000, 7,
                          nullptr, &hole);
            CHECK(r == ReadResult::Ready && au.offset == ranges[0].first);
        }
        r = drive_mp4(store, bytes, [&](Need& n) { return idx.locate_media_tick(store, 25 * 1024, au, n); }, 500000,
                      7, nullptr, &hole);
        CHECK(r == ReadResult::Ready);
        r = drive_mp4(store, bytes, [&](Need& n) { return idx.locate_media_tick(store, 0, au, n); }, 500000, 7,
                      nullptr, &hole);
        CHECK(r == ReadResult::Ready && au.offset == ranges[0].first);
        int64_t ma = -1, mb = -1;
        for (int rep = 0; rep < 2; ++rep) {
            hole = true;
            r = drive_mp4(store, bytes, [&](Need& n) { return idx.first_missing(store, 0, 960, &ma, &mb, n); },
                          500000, 7, nullptr, &hole);
            CHECK(r == ReadResult::Ready && hole);
        }
    }

    // R2: C cached first by hint; inconsistent B must still be rejected through next(), first_missing()
    // and validate_all (physical adjacency/continuity, not timestamp-equality lookup).
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.fragment_count = 3;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        auto moofs = top_level_boxes(bytes, "moof");
        CHECK(moofs.size() == 3);
        size_t tfdt_pos = 0;
        bool found = false;
        for (int64_t i = moofs[1].first; i + 16 <= moofs[1].second; ++i) {
            if (std::memcmp(bytes.data() + i, "tfdt", 4) == 0) { tfdt_pos = static_cast<size_t>(i); found = true; break; }
        }
        CHECK(found);
        // H1: make C (hint 2) start exactly at A's end (a real grid timestamp matching A's end) while the
        // physically intervening B is valid: only physical-chain continuity rejects the hinted C jump.
        size_t tfdt_c_pos = 0;
        bool found_c = false;
        for (int64_t i = moofs[2].first; i + 16 <= moofs[2].second; ++i) {
            if (std::memcmp(bytes.data() + i, "tfdt", 4) == 0) {
                tfdt_c_pos = static_cast<size_t>(i);
                found_c = true;
                break;
            }
        }
        CHECK(found_c);
        const int64_t a_end_tick = 20 * 1024;
        if (found_c) wr_be64(bytes, tfdt_c_pos + 8, static_cast<uint64_t>(a_end_tick));
        const int64_t total = fixture_frames48(f);
        auto make_store = [&](ByteStore& st) {
            st.write(0, bytes.data(), bytes.size());
        };
        // C-first hint/first_missing must not bypass the physically intervening inconsistent B.
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            make_store(st);
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            int64_t ma = -1, mb = -1;
            CHECK(idx.first_missing(st, 50 * 1024, 50 * 1024 + 100, &ma, &mb, n) != ReadResult::Ready);
            AccessUnit au;
            CHECK(idx.locate_media_tick(st, 45 * 1024, au, n) != ReadResult::Ready);
        }
        // first_missing from the head rejects the same B inconsistency.
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            make_store(st);
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            int64_t ma = -1, mb = -1;
            CHECK(idx.first_missing(st, 50 * 1024, 50 * 1024 + 100, &ma, &mb, n) != ReadResult::Ready);
            CHECK(idx.first_missing(st, 0, total, &ma, &mb, n) == ReadResult::Invalid);
        }
        // validate_all fresh index rejects it too.
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            make_store(st);
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            CHECK(idx.validate_all(st, n) == ReadResult::Invalid);
        }
    }
    // R2: hint-cached first fragment with nonzero tfdt and no edit fails the authoritative first check.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.use_elst = false;
        o.tfdt_bias = 1024;
        o.fragment_count = 3;
        auto bytes = build_mp4(f, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        AccessUnit au;
        // H1: a direct hinted locate at a nonzero first tfdt without matching edit must fail Invalid without
        // a separate later head lookup.
        CHECK(idx.locate_media_tick(st, 1024, au, n) == ReadResult::Invalid);
        int64_t ma = -1, mb = -1;
        CHECK(idx.first_missing(st, 0, 960, &ma, &mb, n) == ReadResult::Invalid);
    }

    // R3: leading duration-is-empty fragment must not make fresh next() return End (complete store).
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.leading_empty_fragment = true;
        o.fragment_count = 3;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        AccessUnit au;
        auto r = idx.next(st, au, n);
        if (r != ReadResult::Ready) std::printf("  R3 leading-empty next r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready && au.offset == ranges[0].first);
    }
    // R3: started head scan blocked on missing bytes + later hint cached must not select that later slot as first.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.fragment_count = 6;
        auto bytes = build_mp4(f, o);
        auto moofs = top_level_boxes(bytes, "moof");
        CHECK(moofs.size() == 6);
        // Parse header bytes into a store (drive parse only).
        ByteStore hdr(static_cast<int64_t>(bytes.size()));
        RangeLog plog;
        {
            ByteStore tmp(static_cast<int64_t>(bytes.size()));
            Mp4Index ti;
            bool hk = true;
            Need nn;
            CHECK(drive_mp4(tmp, bytes, [&](Need& n2) { return ti.parse(tmp, n2); }, 20000, 0, &plog, &hk) ==
                  ReadResult::Ready);
        }
        for (const auto& rg : plog.ranges) {
            hdr.write(rg.first, bytes.data() + rg.first, static_cast<size_t>(rg.second - rg.first));
        }
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(hdr, n) == ReadResult::Ready);
        AccessUnit au;
        CHECK(idx.next(hdr, au, n) == ReadResult::NeedBytes);
        // Provide only the target fragment (fragment 3) so the sidx hint can cache it; head still missing.
        const int64_t f3a = moofs[3].first;
        const int64_t f3b = 4 < static_cast<int>(moofs.size()) ? moofs[4].first : static_cast<int64_t>(bytes.size());
        hdr.write(f3a, bytes.data() + f3a, static_cast<size_t>(f3b - f3a));
        int64_t ma = -1, mb = -1;
        ReadResult hr = idx.first_missing(hdr, 35 * 1024, 35 * 1024 + 100, &ma, &mb, n);
        if (hr != ReadResult::NeedBytes) std::printf("  R3 hint first_missing r=%d err=%s ma=%lld mb=%lld\n",
                                                     (int)hr, idx.last_error().c_str(), (long long)ma,
                                                     (long long)mb);
        // H1: a later cached hint cannot return AUs before the physical first fragment/prefix is proven;
        // with missing head bytes the bounded proof suspends with NeedBytes.
        CHECK(hr == ReadResult::NeedBytes);
        ReadResult r = idx.next(hdr, au, n);
        if (r != ReadResult::NeedBytes) std::printf("  R3 blocked-head next r=%d\n", (int)r);
        CHECK(r == ReadResult::NeedBytes);
    }

    // R6: 50,000 contiguous one-sample truns with defaults: bounded operation count, single reserve, no cap hit.
    {
        AacFixture many = synthetic_fixture(48000, 2, 50000);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.one_trun_per_sample = true;
        o.trex_default_size = static_cast<uint32_t>(many.aus[0].size());
        auto bytes = build_mp4(many, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        mp4_test_reset_counters();
        ReadResult r = idx.parse(st, n);
        CHECK(r == ReadResult::Ready);
        r = idx.validate_all(st, n);
        if (r != ReadResult::Ready) std::printf("  R6 many-trun validate r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        const uint64_t ops = mp4_test_last_work_ops();
        const int64_t boxes = mp4_test_box_count();
        if (ops >= 1500000 || boxes >= 65536) {
            std::printf("  R6 many-trun ops=%llu boxes=%lld\n", (unsigned long long)ops, (long long)boxes);
        }
        CHECK(ops < 1500000 && boxes < 65536);
    }

    // R7: one large split moof delivered with tiny fills charges boxes once and completes.
    {
        AacFixture big = synthetic_fixture(48000, 2, 4000);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.one_trun_per_sample = true;
        o.trex_default_size = static_cast<uint32_t>(big.aus[0].size());
        auto bytes = build_mp4(big, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        bool hole = true;
        mp4_test_reset_counters();
        ReadResult r = drive_mp4(st, bytes, [&](Need& n) { return idx.parse(st, n); }, 500000, 3, nullptr, &hole);
        CHECK(r == ReadResult::Ready && hole);
        r = drive_mp4(st, bytes, [&](Need& n) { return idx.validate_all(st, n); }, 500000, 3, nullptr, &hole);
        if (r != ReadResult::Ready) std::printf("  R7 split-moof validate r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready && hole);
        CHECK(mp4_test_box_count() < 65536);
    }
    // R7 + R8: near box cap + 4096-byte LRU metadata/detail budget, metadata insertion evicts detail.
    {
        AacFixture lru = synthetic_fixture(48000, 2, 180);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 2;
        o.leading_free_boxes = 60000;
        o.implicit_default_samples = true;
        o.implicit_default_explicit_offset = true;
        o.trex_default_size = static_cast<uint32_t>(lru.aus[0].size());
        auto bytes = build_mp4(lru, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        mp4_test_set_index_budget(4096);
        Mp4Index idx;
        Need n;
        mp4_test_reset_counters();
        ReadResult r = idx.parse(st, n);
        CHECK(r == ReadResult::Ready);
        AccessUnit au;
        r = idx.locate(st, 10 * 1024, au, n);
        if (r != ReadResult::Ready) std::printf("  R8 LRU loc0 r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        const int64_t boxes_after_first = mp4_test_box_count();
        r = idx.locate(st, 100 * 1024, au, n);
        if (r != ReadResult::Ready) std::printf("  R8 LRU loc1 r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);  // second fragment metadata inserted by evicting first detail
        for (int cyc = 0; cyc < 30; ++cyc) {
            int64_t frame = (cyc % 2 == 0) ? 10 * 1024 : 100 * 1024;
            r = idx.locate(st, frame, au, n);
            if (r != ReadResult::Ready) {
                std::printf("  R8 LRU cycle %d r=%d err=%s\n", cyc, (int)r, idx.last_error().c_str());
                break;
            }
        }
        CHECK(r == ReadResult::Ready);
        CHECK(mp4_test_box_count() < 65536);
        (void)boxes_after_first;
        mp4_test_set_index_budget(16ll << 20);
    }
    // R8 layout: pending fragment metadata is charged with sample detail; this budget fits the first
    // 167-AU slot (samples 4,008 + pending metadata + slot 80) and the second 3-AU slot, while evicting
    // the first detail before the second expansion rather than exceeding the shared budget.
    {
        AacFixture b = synthetic_fixture(48000, 2, 170);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts = {167, 3};
        o.implicit_default_samples = true;
        o.implicit_default_explicit_offset = true;
        o.trex_default_size = static_cast<uint32_t>(b.aus[0].size());
        auto bytes = build_mp4(b, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        mp4_test_set_index_budget(4300);
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        AccessUnit au;
        ReadResult r = idx.locate(st, 100 * 1024, au, n);
        if (r != ReadResult::Ready) std::printf("  R8 layout loc0 r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        r = idx.locate(st, 167 * 1024 + 10, au, n);
        if (r != ReadResult::Ready) std::printf("  R8 layout loc1 r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        mp4_test_set_index_budget(16ll << 20);
    }

    // R9/R10: coarse fragmented grid + hint/sequential/validate consistency with nonzero edit base.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.media_timescale = 1000;
        o.use_elst = true;
        o.fragment_count = 6;
        AacFixture cf = f;
        cf.trim_delay_ticks = 171;  // T(8) at 48 kHz / timescale 1000 (nonzero edit base)
        cf.presentation_frames = cf.total_decode_frames - 8 * 1024 - 1024;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(cf, o, &ranges);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        AccessUnit au;
        ReadResult vr9 = idx.validate_all(st, n);
        if (vr9 != ReadResult::Ready) std::printf("  R9 validate r=%d err=%s\n", (int)vr9, idx.last_error().c_str());
        CHECK(vr9 == ReadResult::Ready);
        // Locate a mid AUs in several entry orders; source positions must be absolute grid AU*1024.
        int64_t ma = -1, mb = -1;
        ReadResult fmr = idx.first_missing(st, 0, 960, &ma, &mb, n);
        if (fmr != ReadResult::Ready) std::printf("  R9 first_missing r=%d err=%s\n", (int)fmr, idx.last_error().c_str());
        CHECK(fmr == ReadResult::Ready);
        ReadResult lr9 = idx.locate(st, 0, au, n);
        if (lr9 != ReadResult::Ready) std::printf("  R9 locate0 r=%d err=%s\n", (int)lr9, idx.last_error().c_str());
        CHECK(lr9 == ReadResult::Ready);
        const int64_t src0 = idx.last_au_source_pos();
        CHECK(src0 >= 0 && src0 % 1024 == 0);
        const int64_t au0 = idx.last_au_ordinal();
        CHECK(au0 >= 0);
        // Every AU returned sequentially has consecutive ordinals and matching dts grid.
        int64_t prev_ord = au0;
        int64_t prev_dts = au.dts;
        for (int k = 0; k < 20; ++k) {
            AccessUnit nx;
            CHECK(idx.next(st, nx, n) == ReadResult::Ready);
            const int64_t ord = idx.last_au_ordinal();
            CHECK(ord == prev_ord + 1);
            CHECK(nx.dts >= prev_dts);
            CHECK(idx.last_au_source_pos() == ord * 1024);
            prev_ord = ord;
            prev_dts = nx.dts;
        }
        // Cold hinted seek on a fresh index (header only in store) resolves same grid position.
        ByteStore hst(static_cast<int64_t>(bytes.size()));
        RangeLog plog;
        {
            ByteStore tmp(static_cast<int64_t>(bytes.size()));
            Mp4Index ti;
            bool hk = true;
            Need nn;
            CHECK(drive_mp4(tmp, bytes, [&](Need& n2) { return ti.parse(tmp, n2); }, 20000, 0, &plog, &hk) ==
                  ReadResult::Ready);
        }
        for (const auto& rg : plog.ranges) {
            hst.write(rg.first, bytes.data() + rg.first, static_cast<size_t>(rg.second - rg.first));
        }
        Mp4Index hidx;
        CHECK(hidx.parse(hst, n) == ReadResult::Ready);
        // Use a target inside fragment 3; drive fills only what the hint needs on the sparse store.
        bool hk = true;
        ReadResult hr = drive_mp4(hst, bytes, [&](Need& nn) { return hidx.locate(hst, 12000, au, nn); }, 100000,
                                  0, nullptr, &hk);
        if (hr != ReadResult::Ready) std::printf("  R9 cold hint r=%d err=%s\n", (int)hr, hidx.last_error().c_str());
        CHECK(hr == ReadResult::Ready);
        // The full sequential index locate of the same target must match the cold hinted one.
        Mp4Index full_again;
        ByteStore fst(static_cast<int64_t>(bytes.size()));
        fst.write(0, bytes.data(), bytes.size());
        AccessUnit au_seek;
        ReadResult fr = full_again.parse(fst, n);
        if (fr == ReadResult::Ready) fr = full_again.locate(fst, 12000, au_seek, n);
        if (fr != ReadResult::Ready) std::printf("  R9 full locate r=%d err=%s\n", (int)fr, full_again.last_error().c_str());
        CHECK(fr == ReadResult::Ready);
        CHECK(au_seek.offset == au.offset && full_again.last_au_source_pos() == hidx.last_au_source_pos());
    }
    // R10: inconsistent progressive/fragmented maps are rejected before readiness.
    {
        Mp4Options bad;
        bad.stts_fixed_delta = 512;  // 48 kHz / timescale 48,000 declares half-frame LC AUs
        auto bytes = build_mp4(f, bad);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Invalid);
    }
    {
        Mp4Options bad;
        bad.fragmented = true;
        bad.with_sidx = false;
        bad.use_elst = false;
        bad.sample_duration_override = 512;
        bad.fragment_count = 2;
        auto bytes = build_mp4(f, bad);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        CHECK(idx.validate_all(st, n) == ReadResult::Invalid);
    }
    // R11 parser: fragmented iTunSMPB is deferred; valid tag trims only at EOF, understated tag rejects
    // consistently with validate_all.
    {
        AacFixture it = f;
        it.trim_delay_ticks = 128;
        it.presentation_frames = it.total_decode_frames - 128 - 333;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.use_itun = true;
        o.fragment_count = 2;
        auto bytes = build_mp4(it, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        CHECK(!idx.presentation_length_exact());
        CHECK(idx.validate_all(st, n) == ReadResult::Ready);
        CHECK(idx.presentation_length_exact());
        CHECK(idx.media_frames48() == fixture_frames48(it));
    }
    {
        AacFixture it = f;
        it.trim_delay_ticks = 128;
        it.presentation_frames = it.total_decode_frames - 128 - 333;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.use_itun = true;
        o.itun_understated = true;
        o.fragment_count = 2;
        auto bytes = build_mp4(it, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        CHECK(idx.validate_all(st, n) == ReadResult::Invalid);
    }
    // R26: ASC zero padding accepted; nonzero after explicit absent SBR rejected.
    {
        AacFixture a = f;
        a.asc.push_back(0x00);
        auto bytes = build_mp4(a, Mp4Options{});
        ByteStore st2(static_cast<int64_t>(bytes.size()));
        st2.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st2, n) == ReadResult::Ready);
        a.asc.push_back(0x01);  // valid prefix + nonzero garbage padding
        auto bad = build_mp4(a, Mp4Options{});
        ByteStore st3(static_cast<int64_t>(bad.size()));
        st3.write(0, bad.data(), bad.size());
        Mp4Index idx3;
        CHECK(idx3.parse(st3, n) == ReadResult::Invalid);
    }
    // R26: exact metadata field consumption and nonzero trex description.
    {
        for (int kind = 0; kind < 6; ++kind) {
            Mp4Options o;
            if (kind == 0) o.stts_extra_bytes = true;
            if (kind == 1) { o.fragmented = true; o.with_sidx = false; o.tfhd_extra_bytes = true; }
            if (kind == 2) { o.fragmented = true; o.with_sidx = false; o.tfhd_version_nonzero = true; }
            if (kind == 3) { o.fragmented = true; o.with_sidx = false; o.trun_extra_bytes = true; }
            if (kind == 4) { o.fragmented = true; o.with_sidx = false; o.trex_desc_zero = true; }
            if (kind == 5) { o.fragmented = true; o.with_sidx = false; o.trex_desc2 = true; }
            auto bytes = build_mp4(f, o);
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            Need n;
            ReadResult r = idx.parse(st, n);
            if (r == ReadResult::Ready) r = idx.validate_all(st, n);
            if (!(r == ReadResult::Invalid || r == ReadResult::Unsupported)) {
                std::printf("  R26 metadata case %d accepted r=%d\n", kind, (int)r);
            }
            CHECK(r == ReadResult::Invalid || r == ReadResult::Unsupported);
        }
    }
    // R28: eof() means completed fragment discovery/exhausted sequential cursor; both set it.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.fragment_count = 3;
        auto bytes = build_mp4(f, o);
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            CHECK(!idx.eof());
            CHECK(idx.validate_all(st, n) == ReadResult::Ready);
            CHECK(idx.eof());
        }
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            CHECK(!idx.eof());
            AccessUnit au;
            ReadResult r = ReadResult::Ready;
            for (int k = 0; k < 10000 && r == ReadResult::Ready; ++k) r = idx.next(st, au, n);
            CHECK(r == ReadResult::End && idx.eof());
        }
    }
}

// ============================================================================================
// W3-A fix 4 regressions (H1-H12, M1-M11, L1-L6)
// ============================================================================================

static size_t find_box_type(const std::vector<uint8_t>& b, const char* type, size_t from = 0) {
    const size_t n = b.size();
    if (n < 4) return std::string::npos;
    for (size_t i = from; i + 4 <= n; ++i) {
        if (std::memcmp(b.data() + i, type, 4) == 0) return i;
    }
    return std::string::npos;
}

static void test_w3a_fix4_parser() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = parser_fixture();  // 60 AUs

    // H1: sidx hint forging a moof/mdat inside a free box must not supply media.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.use_elst = false;
        o.fragment_count = 2;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto base = build_mp4(f, o, &ranges);
        auto moofs = top_level_boxes(base, "moof");
        auto sidxs = top_level_boxes(base, "sidx");
        CHECK(moofs.size() == 2 && sidxs.size() == 1 && ranges.size() == 60);
        if (moofs.size() == 2 && sidxs.size() == 1 && ranges.size() == 60) {
            const int64_t off2 = moofs[1].first;
            const int64_t first_moof = moofs[0].first;
            const size_t copy_len = base.size() - static_cast<size_t>(off2);
            const int64_t free_total = static_cast<int64_t>(8 + 16 + copy_len + 16);
            const int64_t fake_off = off2 + 8 + 16;
            const int64_t expected_real = ranges[35].first + free_total;
            std::vector<uint8_t> forged;
            forged.reserve(base.size() + static_cast<size_t>(free_total));
            forged.insert(forged.end(), base.begin(), base.begin() + static_cast<size_t>(off2));
            std::vector<uint8_t> fh(8, 0);
            wr_be32(fh, 0, static_cast<uint32_t>(free_total));
            std::memcpy(fh.data() + 4, "free", 4);
            forged.insert(forged.end(), fh.begin(), fh.end());
            forged.insert(forged.end(), 16, 0);
            forged.insert(forged.end(), base.begin() + static_cast<size_t>(off2), base.end());
            forged.insert(forged.end(), 16, 0);
            // Real second fragment lives after the free box (its layout is unchanged).
            forged.insert(forged.end(), base.begin() + static_cast<size_t>(off2), base.end());
            // Hint 0 spans to the forged moof inside the free payload; hint 1 points at the forged moof.
            wr_be32(forged, static_cast<size_t>(sidxs[0].first) + 32, static_cast<uint32_t>(fake_off - first_moof));
            ByteStore st(static_cast<int64_t>(forged.size()));
            st.write(0, forged.data(), forged.size());
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            AccessUnit au;
            const int64_t tick = 35 * 1024;
            ReadResult r = idx.locate_media_tick(st, tick, au, n);
            CHECK(r == ReadResult::Ready);
            if (r == ReadResult::Ready) CHECK(au.offset == expected_real);
            if (r == ReadResult::Ready && au.offset != expected_real) {
                std::printf("  H1 forged hint supplied offset=%lld expected=%lld fake=%lld\n", (long long)au.offset,
                            (long long)expected_real, (long long)fake_off);
            }
        }
    }

    // H2: multi-mdat fragment with intervening free box + unreferenced trailing mdat, full store, exact-hole
    // sparse fills, split fills and LRU detail reload must agree on offsets and deterministic byte_size.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 2;
        o.multi_mdat = true;
        o.multi_mdat_gap = 13;
        o.unreferenced_trailing_mdat = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        CHECK(ranges.size() == 60);
        ByteStore full(static_cast<int64_t>(bytes.size()));
        full.write(0, bytes.data(), bytes.size());
        {
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(full, n) == ReadResult::Ready);
            CHECK(idx.validate_all(full, n) == ReadResult::Ready);
            AccessUnit au;
            CHECK(idx.locate(full, 5 * 1024, au, n) == ReadResult::Ready && au.offset == ranges[5].first);
            CHECK(idx.locate(full, 35 * 1024, au, n) == ReadResult::Ready && au.offset == ranges[35].first);
        }
        for (int split : {0, 37}) {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            Mp4Index idx;
            bool hole = true;
            RangeLog log;
            ReadResult r = drive_mp4(st, bytes, [&](Need& n) { return idx.parse(st, n); }, 50000, split, &log,
                                     &hole);
            if (r != ReadResult::Ready) std::printf("  H2 parse split=%d r=%d err=%s\n", split, (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && hole);
            r = drive_mp4(st, bytes, [&](Need& n) { return idx.validate_all(st, n); }, 50000, split, nullptr, &hole);
            if (r != ReadResult::Ready) std::printf("  H2 validate split=%d r=%d err=%s\n", split, (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && hole);
            AccessUnit au;
            Need n2;
            ReadResult lr = idx.locate(st, 35 * 1024, au, n2);
            CHECK(lr == ReadResult::Ready && au.offset == ranges[35].first);
        }
    }

    // H2 (free before a referenced mdat): insert a free box between moof and the referenced mdat and shift
    // every trun data_offset; sparse header discovery must skip it and remain deterministic.
    {
        AacFixture one = synthetic_fixture(48000, 2, 8);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 1;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto orig = build_mp4(one, o, &ranges);
        auto moofs = top_level_boxes(orig, "moof");
        CHECK(moofs.size() == 1 && ranges.size() == 8);
        if (moofs.size() == 1 && !ranges.empty()) {
            const int64_t moof_end = moofs[0].second;
            const int64_t free_total = 8 + 24;
            std::vector<uint8_t> bytes;
            bytes.reserve(orig.size() + static_cast<size_t>(free_total));
            bytes.insert(bytes.end(), orig.begin(), orig.begin() + static_cast<size_t>(moof_end));
            std::vector<uint8_t> fh(8 + 24, 0);
            wr_be32(fh, 0, static_cast<uint32_t>(free_total));
            std::memcpy(fh.data() + 4, "free", 4);
            bytes.insert(bytes.end(), fh.begin(), fh.end());
            bytes.insert(bytes.end(), orig.begin() + static_cast<size_t>(moof_end), orig.end());
            // Patch every trun data_offset inside the moof.
            size_t tp = find_box_type(bytes, "trun", static_cast<size_t>(moofs[0].first));
            while (tp != std::string::npos && tp + 16 <= static_cast<size_t>(moof_end)) {
                const uint32_t flags = (uint32_t(bytes[tp + 5]) << 16) | (uint32_t(bytes[tp + 6]) << 8) |
                                       uint32_t(bytes[tp + 7]);
                if (flags & 1u) {
                    const uint32_t off = rd_be32(bytes, tp + 12);
                    wr_be32(bytes, tp + 12, off + static_cast<uint32_t>(free_total));
                }
                tp = find_box_type(bytes, "trun", tp + 4);
            }
            ByteStore st(static_cast<int64_t>(bytes.size()));
            Mp4Index idx;
            Need n;
            bool hole = true;
            ReadResult r = drive_mp4(st, bytes, [&](Need& nn) { return idx.parse(st, nn); }, 20000, 5, nullptr, &hole);
            if (r != ReadResult::Ready) std::printf("  H2 free-before-mdat parse r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && hole);
            r = drive_mp4(st, bytes, [&](Need& nn) { return idx.validate_all(st, nn); }, 20000, 5, nullptr, &hole);
            CHECK(r == ReadResult::Ready && hole);
            AccessUnit au;
            CHECK(idx.locate(st, 0, au, n) == ReadResult::Ready &&
                  au.offset == ranges[0].first + free_total);
            CHECK(idx.locate(st, 5 * 1024, au, n) == ReadResult::Ready &&
                  au.offset == ranges[5].first + free_total);
        }
    }

    // H2 LRU reload: evict fragment detail and reload repeatedly; deterministic byte_size must agree.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 2;
        o.multi_mdat = true;
        o.multi_mdat_gap = 17;
        o.unreferenced_trailing_mdat = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        mp4_test_set_index_budget(1000);
        {
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            AccessUnit au;
            for (int cyc = 0; cyc < 20; ++cyc) {
                const int frag = cyc % 2;
                const int64_t frame = frag == 0 ? 5 * 1024 : 35 * 1024;
                const size_t ridx = static_cast<size_t>(frag == 0 ? 5 : 35);
                ReadResult r = idx.locate(st, frame, au, n);
                if (r != ReadResult::Ready) {
                    std::printf("  H2 LRU cyc=%d r=%d err=%s\n", cyc, (int)r, idx.last_error().c_str());
                    break;
                }
                CHECK(au.offset == ranges[ridx].first);
            }
        }
        mp4_test_set_index_budget(16ll << 20);
    }

    // H4: 50,000 trex IDs parse in bounded time (O(1) duplicate set), plus 4,096 sidx hints parse quickly.
    {
        AacFixture fx_small = synthetic_fixture(48000, 2, 12);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 1;
        o.extra_trex_ids = 50000;
        auto bytes = build_mp4(fx_small, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        const auto t0 = std::chrono::steady_clock::now();
        mp4_test_reset_counters();
        Mp4Index idx;
        Need n;
        ReadResult r = idx.parse(st, n);
        const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                            std::chrono::steady_clock::now() - t0).count();
        if (r != ReadResult::Ready) std::printf("  H4 trex parse r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        CHECK(ms < 5000);
        CHECK(mp4_test_last_work_ops() < mp4_test_default_work_ceiling());
        (void)ms;
    }
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 1;
        auto base = build_mp4(f, o);
        auto moofs = top_level_boxes(base, "moof");
        CHECK(moofs.size() == 1);
        if (moofs.size() == 1) {
            auto ftyp_end = static_cast<size_t>(rd_be32(base, 0));
            auto moovs = top_level_boxes(base, "moov");
            CHECK(moofs.size() == 1 && moovs.size() == 1);
            // Insert a 4096-reference sidx immediately before the moof; first_offset=0 anchors hint 0 at moof.
            const uint32_t refs = 4096;
            std::vector<uint8_t> sp;
            sp.resize(4 * 5 + 4 + refs * 12, 0);
            // fullbox version/flags(4), refID, timescale, ept, first_offset, reserved, count
            auto wr32 = [&](size_t off, uint32_t v) {
                sp[off] = static_cast<uint8_t>(v >> 24);
                sp[off + 1] = static_cast<uint8_t>(v >> 16);
                sp[off + 2] = static_cast<uint8_t>(v >> 8);
                sp[off + 3] = static_cast<uint8_t>(v);
            };
            wr32(4, 1);                        // reference_ID
            wr32(8, 48000);                    // timescale
            wr32(12, 0);                       // earliest_presentation_time
            wr32(16, 0);                       // first_offset
            sp[22] = static_cast<uint8_t>(refs >> 8);
            sp[23] = static_cast<uint8_t>(refs);
            for (uint32_t i = 0; i < refs; ++i) {
                const size_t ro = 24 + static_cast<size_t>(i) * 12;
                wr32(ro, 1);                    // reference_type=0, referenced_size=1
                wr32(ro + 4, 1024);             // subsegment_duration
                wr32(ro + 8, 0x90000000u);
            }
            std::vector<uint8_t> sidx;
            {
                const uint32_t total = static_cast<uint32_t>(8 + sp.size());
                sidx.resize(4);
                sidx[0] = static_cast<uint8_t>(total >> 24);
                sidx[1] = static_cast<uint8_t>(total >> 16);
                sidx[2] = static_cast<uint8_t>(total >> 8);
                sidx[3] = static_cast<uint8_t>(total);
                sidx.insert(sidx.end(), {'s', 'i', 'd', 'x'});
                sidx.insert(sidx.end(), sp.begin(), sp.end());
            }
            std::vector<uint8_t> bytes;
            const auto moof_off = static_cast<size_t>(moofs[0].first);
            bytes.insert(bytes.end(), base.begin(), base.begin() + static_cast<ptrdiff_t>(moof_off));
            bytes.insert(bytes.end(), sidx.begin(), sidx.end());
            bytes.insert(bytes.end(), base.begin() + static_cast<ptrdiff_t>(moof_off), base.end());
            (void)ftyp_end;
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            const auto t0 = std::chrono::steady_clock::now();
            mp4_test_reset_counters();
            Mp4Index idx;
            Need n;
            ReadResult r = idx.parse(st, n);
            const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                std::chrono::steady_clock::now() - t0).count();
            if (r != ReadResult::Ready) std::printf("  H4 4k-sidx parse r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready);
            CHECK(ms < 5000);
            CHECK(mp4_test_peak_call_work_ops() < mp4_test_default_work_ceiling());
        }
    }

    // H4/M3: 50,000 leading mdat boxes and 100,000 default-sized AUs: bounded work and ordered lookup.
    {
        AacFixture many = synthetic_fixture(48000, 2, 100000);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 1;
        o.leading_mdat_boxes = 50000;
        auto bytes = build_mp4(many, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        const auto t0 = std::chrono::steady_clock::now();
        mp4_test_reset_counters();
        ReadResult r = drive_mp4(st, bytes, [&](Need& nn) { return idx.parse(st, nn); }, 100000, 0, nullptr,
                                 nullptr);
        if (r == ReadResult::Ready) {
            r = drive_mp4(st, bytes, [&](Need& nn) { return idx.validate_all(st, nn); }, 100000, 0, nullptr,
                           nullptr);
        }
        const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                            std::chrono::steady_clock::now() - t0).count();
        if (r != ReadResult::Ready) std::printf("  H4 50k-mdats r=%d err=%s\n", (int)r, idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        CHECK(ms < 15000);
        CHECK(mp4_test_box_count() < 65536);
        CHECK(mp4_test_peak_call_work_ops() <= mp4_test_default_work_ceiling());
    }

    // M2: two 500,000-AU fragments exceed the single-detail 16 MiB budget; hint seeks and fall-through EOF
    // clamps must never latch valid media Invalid, warm/cold/split-feed must agree.
    {
        AacFixture big;
        big.rate = 48000;
        big.channels = 2;
        big.asc = lc_asc(48000, 2);
        const std::vector<uint8_t> au = silent_lc_stereo_au();
        big.aus.assign(1000000, au);
        big.total_decode_frames = 1000000LL * 1024;
        big.presentation_frames = big.total_decode_frames;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.use_elst = false;
        o.frag_counts = {500000, 500000};
        auto bytes = build_mp4(big, o);
        ByteStore full(static_cast<int64_t>(bytes.size()));
        full.write(0, bytes.data(), bytes.size());
        const int64_t beyond = 1000000LL * 1024 + 777777;
        int64_t warm_off = -1;
        auto retry_call = [&](auto&& op) {
            ReadResult rr = ReadResult::Yield;
            for (int tries = 0; tries < 256; ++tries) {
                rr = op();
                if (rr != ReadResult::Yield) break;
            }
            return rr;
        };
        {
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(full, n) == ReadResult::Ready);
            AccessUnit au;
            CHECK(retry_call([&] { return idx.locate_media_tick(full, 1000LL * 1024, au, n); }) ==
                  ReadResult::Ready);
            CHECK(retry_call([&] { return idx.locate_media_tick(full, 900000LL * 1024, au, n); }) ==
                  ReadResult::Ready);
            ReadResult r = retry_call([&] { return idx.locate_media_tick(full, beyond, au, n); });
            if (r != ReadResult::Ready) std::printf("  M2 warm beyond r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready);
            if (r == ReadResult::Ready) warm_off = au.offset;
            CHECK(retry_call([&] { return idx.validate_all(full, n); }) == ReadResult::Ready);
        }
        {
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(full, n) == ReadResult::Ready);
            AccessUnit au;
            ReadResult r = retry_call([&] { return idx.locate_media_tick(full, beyond, au, n); });
            CHECK(r == ReadResult::Ready && au.offset == warm_off);
        }
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            Mp4Index idx;
            bool hole = true;
            AccessUnit au;
            ReadResult r = drive_mp4(st, bytes, [&](Need& n) { return idx.locate_media_tick(st, beyond, au, n); },
                                     50000, 65536, nullptr, &hole);
            if (r != ReadResult::Ready) std::printf("  M2 split beyond r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && hole && au.offset == warm_off);
        }
        // M2/Priority 1: a real per-call work ceiling yields CPU-only continuations that resume cleanly,
        // with separate cumulative/peak counters and no fabricated byte requests or Invalid latch.
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            mp4_test_set_work_ceiling(1500000);
            mp4_test_reset_counters();
            Mp4Index idx;
            Need n;
            ReadResult r = idx.parse(st, n);
            CHECK(r == ReadResult::Ready);
            bool hole = true;
            AccessUnit au;
            r = drive_mp4(st, bytes, [&](Need& nn) { return idx.locate_media_tick(st, beyond, au, nn); }, 200000, 0,
                          nullptr, &hole);
            if (r != ReadResult::Ready) std::printf("  M2 ceiling locate r=%d err=%s yields=%llu\n", (int)r,
                                                    idx.last_error().c_str(),
                                                    (unsigned long long)mp4_test_work_yield_count());
            CHECK(r == ReadResult::Ready && hole && au.offset == warm_off);
            CHECK(mp4_test_work_yield_count() > 0);
            CHECK(mp4_test_peak_call_work_ops() > 0);
            // H4: assert the configured 1.5M ceiling, not the 4M production default.
            CHECK(mp4_test_peak_call_work_ops() <= 1500000);
            CHECK(mp4_test_peak_call_work_ops() < mp4_test_default_work_ceiling());
            CHECK(mp4_test_total_work_ops() >= mp4_test_peak_call_work_ops());
            r = drive_mp4(st, bytes, [&](Need& nn) { return idx.validate_all(st, nn); }, 200000, 0, nullptr, &hole);
            CHECK(r == ReadResult::Ready);
            mp4_test_set_work_ceiling(0);
        }
        // Low fix9: production-ceiling (4,000,000) locate_media_tick/next must not overshoot by one op.
        {
            mp4_test_set_work_ceiling(0);
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(full, n) == ReadResult::Ready);
            mp4_test_reset_counters();
            AccessUnit au;
            ReadResult r = retry_call([&] { return idx.locate_media_tick(full, beyond, au, n); });
            if (r != ReadResult::Ready) std::printf("  M2 prod-ceiling locate r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && au.offset == warm_off);
            CHECK(mp4_test_peak_call_work_ops() > 0);
            CHECK(mp4_test_peak_call_work_ops() <= mp4_test_default_work_ceiling());
            ReadResult nr = retry_call([&] { return idx.next(full, au, n); });
            CHECK(nr == ReadResult::Ready || nr == ReadResult::End);
            CHECK(mp4_test_peak_call_work_ops() <= mp4_test_default_work_ceiling());
        }
    }

    // M3: 60,000 leading free boxes are a monotonic frontier (no retained offset set) and 690,000 AUs are
    // charged; the index budget includes all retained containers.
    {
        AacFixture many = synthetic_fixture(48000, 2, 690000);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 1;
        o.leading_free_boxes = 60000;
        o.implicit_default_samples = true;
        o.implicit_default_explicit_offset = true;
        o.trex_default_size = static_cast<uint32_t>(many.aus[0].size());
        auto bytes = build_mp4(many, o);
        mp4_test_set_index_budget(16ll << 20);
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            Need n;
            ReadResult r = idx.parse(st, n);
            if (r == ReadResult::Ready) r = idx.validate_all(st, n);
            if (r != ReadResult::Ready) std::printf("  M3 default-budget r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready);
        }
        mp4_test_set_index_budget(16500000);
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            Need n;
            ReadResult r = idx.parse(st, n);
            if (r == ReadResult::Ready) r = idx.validate_all(st, n);
            CHECK(r != ReadResult::Ready);
        }
        mp4_test_set_index_budget(16600000);
        {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            Need n;
            ReadResult r = idx.parse(st, n);
            if (r == ReadResult::Ready) r = idx.validate_all(st, n);
            if (r != ReadResult::Ready) std::printf("  M3 16.6M-budget r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready);
        }
        // M3 accounting threshold: 690,000 * 24 = 16,560,000 bytes fits the 16 MiB retained budget; 700,000
        // * 24 = 16,800,000 exceeds it and must reject deterministically before expanding sample detail.
        {
            AacFixture too_many = synthetic_fixture(48000, 2, 700000);
            Mp4Options o2;
            o2.fragmented = true;
            o2.with_sidx = false;
            o2.use_elst = false;
            o2.fragment_count = 1;
            o2.implicit_default_samples = true;
            o2.implicit_default_explicit_offset = true;
            o2.trex_default_size = static_cast<uint32_t>(too_many.aus[0].size());
            auto b2 = build_mp4(too_many, o2);
            ByteStore st2(static_cast<int64_t>(b2.size()));
            st2.write(0, b2.data(), b2.size());
            mp4_test_set_index_budget(16ll << 20);
            Mp4Index idx2;
            Need n2;
            ReadResult r2 = idx2.parse(st2, n2);
            if (r2 == ReadResult::Ready) r2 = idx2.validate_all(st2, n2);
            if (r2 != ReadResult::Unsupported) std::printf("  M3 700k budget r=%d err=%s\n", (int)r2,
                                                           idx2.last_error().c_str());
            CHECK(r2 == ReadResult::Unsupported);
        }
        mp4_test_set_index_budget(16ll << 20);
    }
    // M3: 167+3 reload rejection with pending metadata charged (insertion succeeds under the 4,200-byte
    // layout; the 167-AU detail reload needs samples 4,008 + both slots 160 + pending metadata > 4,200 and
    // is rejected deterministically as Unsupported).
    {
        AacFixture b = synthetic_fixture(48000, 2, 170);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts = {167, 3};
        o.implicit_default_samples = true;
        o.implicit_default_explicit_offset = true;
        o.trex_default_size = static_cast<uint32_t>(b.aus[0].size());
        auto bytes = build_mp4(b, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        mp4_test_set_index_budget(4200);
        {
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            AccessUnit au;
            CHECK(idx.locate(st, 100 * 1024, au, n) == ReadResult::Ready);
            CHECK(idx.locate(st, 167 * 1024 + 10, au, n) == ReadResult::Ready);
            const ReadResult back = idx.locate(st, 100 * 1024, au, n);
            CHECK(back == ReadResult::Unsupported);  // deterministic rejection of the tight-layout reload
            CHECK(idx.last_error().find("index budget") != std::string::npos);
        }
        mp4_test_set_index_budget(16ll << 20);
    }

    // L1: FullBox table versions are validated (stts/stsc/stsz/stco/co64 and full moov boxes).
    {
        for (int variant = 0; variant < 2; ++variant) {
            Mp4Options o;
            o.co64 = variant == 1;
            auto base = build_mp4(f, o);
            for (const char* ty : {variant == 1 ? "co64" : "stco", "stts", "stsc", "stsz"}) {
                auto pos = find_box_type(base, ty);
                CHECK(pos != std::string::npos);
                if (pos == std::string::npos) continue;
                std::vector<uint8_t> mut = base;
                mut[pos + 4] = 255;  // version
                ByteStore st(static_cast<int64_t>(mut.size()));
                st.write(0, mut.data(), mut.size());
                Mp4Index idx;
                Need n;
                CHECK(idx.parse(st, n) == ReadResult::Invalid);
            }
            // Flags mutation on stts must also be rejected.
            auto sp = find_box_type(base, "stts");
            if (sp != std::string::npos) {
                std::vector<uint8_t> mut = base;
                mut[sp + 5] = 1;
                ByteStore st(static_cast<int64_t>(mut.size()));
                st.write(0, mut.data(), mut.size());
                Mp4Index idx;
                Need n;
                CHECK(idx.parse(st, n) == ReadResult::Invalid);
            }
            // mvhd version 255 rejected too.
            auto mp = find_box_type(base, "mvhd");
            if (mp != std::string::npos) {
                std::vector<uint8_t> mut = base;
                mut[mp + 4] = 255;
                ByteStore st(static_cast<int64_t>(mut.size()));
                st.write(0, mut.data(), mut.size());
                Mp4Index idx;
                Need n;
                CHECK(idx.parse(st, n) == ReadResult::Invalid);
            }
        }
        // Additional FullBox version/flags mutations (ctts, elst, trex, sidx, fragmented tables).
        auto reject_parse = [&](const Mp4Options& o2, bool validate) {
            auto bytes2 = build_mp4(f, o2);
            ByteStore st(static_cast<int64_t>(bytes2.size()));
            st.write(0, bytes2.data(), bytes2.size());
            Mp4Index idx;
            Need n;
            ReadResult r = idx.parse(st, n);
            if (r == ReadResult::Ready && validate) r = idx.validate_all(st, n);
            CHECK(r == ReadResult::Invalid || r == ReadResult::Unsupported);
        };
        {
            Mp4Options o2;
            o2.nonzero_ctts = true;
            o2.ctts_version = 1;
            reject_parse(o2, false);
            o2 = Mp4Options{};
            o2.nonzero_ctts = true;
            o2.ctts_flags = 1;
            reject_parse(o2, false);
            o2 = Mp4Options{};
            o2.elst_version = 2;
            reject_parse(o2, false);
            o2 = Mp4Options{};
            o2.elst_flags = 1;
            reject_parse(o2, false);
            o2 = Mp4Options{};
            o2.fragmented = true;
            o2.with_sidx = false;
            o2.trex_version = 1;
            reject_parse(o2, true);
            o2 = Mp4Options{};
            o2.fragmented = true;
            o2.with_sidx = false;
            o2.trex_flags = 1;
            reject_parse(o2, true);
            o2 = Mp4Options{};
            o2.fragmented = true;
            o2.with_sidx = false;
            o2.trun_version = 2;
            reject_parse(o2, true);
            // Nonzero sidx flags are not a valid hint table; the optional hints are ignored while the valid
            // file itself still parses/validates.
            o2 = Mp4Options{};
            o2.fragmented = true;
            o2.with_sidx = true;
            o2.sidx_flags = 1;
            auto sbytes = build_mp4(f, o2);
            ByteStore sst(static_cast<int64_t>(sbytes.size()));
            sst.write(0, sbytes.data(), sbytes.size());
            Mp4Index sidx_idx;
            Need sn;
            CHECK(sidx_idx.parse(sst, sn) == ReadResult::Ready);
            CHECK(sidx_idx.validate_all(sst, sn) == ReadResult::Ready);
        }
    }

    // H6: integral AU count drives unedited length and iTunSMPB proof in both tick-rounding directions, on
    // progressive and fragmented containers, plain and iTunSMPB.
    {
        AacFixture two = synthetic_fixture(48000, 2, 2);
        // Round-up (ticks 0,21,43) plain progressive.
        {
            Mp4Options o;
            o.media_timescale = 1000;
            o.use_elst = false;
            auto bytes = build_mp4(two, o);
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            CHECK(idx.presentation_length_exact());
            CHECK(idx.media_frames48() == 2048);
            CHECK(idx.total_frames48() == 2048);
        }
        // Round-down container total ticks 42 (stts fixed delta 21) plain progressive.
        {
            Mp4Options o;
            o.media_timescale = 1000;
            o.use_elst = false;
            o.stts_fixed_delta = 21;
            auto bytes = build_mp4(two, o);
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            Need n;
            ReadResult r = idx.parse(st, n);
            if (r != ReadResult::Ready) std::printf("  H6 down plain r=%d err=%s\n", (int)r, idx.last_error().c_str());
            CHECK(r == ReadResult::Ready);
            CHECK(idx.media_frames48() == 2048);
        }
        // Round-up/down plain fragmented.
        for (int down = 0; down < 2; ++down) {
            Mp4Options o;
            o.fragmented = true;
            o.with_sidx = false;
            o.use_elst = false;
            o.media_timescale = 1000;
            o.fragment_count = 2;
            if (down) o.sample_duration_override = 21;
            auto bytes = build_mp4(two, o);
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            Need n;
            ReadResult r = idx.parse(st, n);
            if (r == ReadResult::Ready) r = idx.validate_all(st, n);
            if (r != ReadResult::Ready) std::printf("  H6 frag down=%d r=%d err=%s\n", down, (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready);
            CHECK(idx.media_frames48() == 2048);
        }
        // iTunSMPB sum of 2,048 source samples passes with coarse ticks, progressive and fragmented.
        AacFixture tagged = synthetic_fixture(48000, 2, 2);
        tagged.presentation_frames = 1700;  // pad = 348, sum = 2048
        for (int frag = 0; frag < 2; ++frag) {
            for (int down = 0; down < 2; ++down) {
                Mp4Options o;
                o.media_timescale = 1000;
                o.use_elst = false;
                o.use_itun = true;
                if (frag) {
                    o.fragmented = true;
                    o.with_sidx = false;
                    o.fragment_count = 2;
                    if (down) o.sample_duration_override = 21;
                } else if (down) {
                    o.stts_fixed_delta = 21;
                }
                auto bytes = build_mp4(tagged, o);
                ByteStore st(static_cast<int64_t>(bytes.size()));
                st.write(0, bytes.data(), bytes.size());
                Mp4Index idx;
                Need n;
                ReadResult r = idx.parse(st, n);
                if (r == ReadResult::Ready && frag) r = idx.validate_all(st, n);
                if (r != ReadResult::Ready) std::printf("  H6 iTun frag=%d down=%d r=%d err=%s\n", frag, down,
                                                        (int)r, idx.last_error().c_str());
                CHECK(r == ReadResult::Ready);
                CHECK(idx.media_frames48() == 1700);
            }
        }
    }

    // H7 parser: unknown duration (zero mvhd, no mehd/sidx) + valid iTunSMPB delay does not fail moov parse
    // and reconciles at EOF.
    {
        AacFixture it = synthetic_fixture(48000, 2, 12);
        it.trim_delay_ticks = 128;
        it.presentation_frames = it.total_decode_frames - 128 - 333;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.use_itun = true;
        o.zero_mvhd_duration = true;
        o.fragment_count = 2;
        auto bytes = build_mp4(it, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        ReadResult r = idx.parse(st, n);
        if (r != ReadResult::Ready) std::printf("  H7 unknown-duration parse r=%d err=%s\n", (int)r,
                                                idx.last_error().c_str());
        CHECK(r == ReadResult::Ready);
        CHECK(!idx.presentation_length_exact());
        CHECK(idx.validate_all(st, n) == ReadResult::Ready);
        CHECK(idx.media_frames48() == fixture_frames48(it));
    }

    // H4: implicit first-mdat free/skip search is bounded by the logical box cap and cannot walk
    // unbounded padding boxes before samples are built.
    {
        AacFixture f2 = synthetic_fixture(48000, 2, 4);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 1;
        o.implicit_default_samples = true;
        o.implicit_default_explicit_offset = false;
        o.trex_default_size = static_cast<uint32_t>(f2.aus[0].size());
        o.leading_free_between_moof_mdat = 70000;  // > kMaxBoxes (65536) tiny free boxes
        auto bytes = build_mp4(f2, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        mp4_test_reset_counters();
        const ReadResult vr = idx.validate_all(st, n);
        CHECK(vr == ReadResult::Invalid || vr == ReadResult::Unsupported);
        CHECK(mp4_test_peak_call_work_ops() <= mp4_test_default_work_ceiling());
    }

    // H4: parse_sidx enforces the per-call continuation ceiling across successive index boxes; Yield
    // reports an empty Need and the next call resumes on the saved box.
    {
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 2;
        auto base = build_mp4(f, o);
        auto moofs = top_level_boxes(base, "moof");
        CHECK(moofs.size() == 2);
        if (moofs.size() == 2) {
            const uint32_t refs = 4096;
            std::vector<uint8_t> sidx_box;
            {
                std::vector<uint8_t> sp;
                auto wr32 = [&](size_t off, uint32_t v) {
                    sp[off] = static_cast<uint8_t>(v >> 24);
                    sp[off + 1] = static_cast<uint8_t>(v >> 16);
                    sp[off + 2] = static_cast<uint8_t>(v >> 8);
                    sp[off + 3] = static_cast<uint8_t>(v);
                };
                sp.resize(24 + static_cast<size_t>(refs) * 12, 0);
                wr32(4, 1);
                wr32(8, 48000);
                wr32(12, 0);
                wr32(16, 0);
                sp[22] = static_cast<uint8_t>(refs >> 8);
                sp[23] = static_cast<uint8_t>(refs);
                for (uint32_t i = 0; i < refs; ++i) {
                    const size_t ro = 24 + static_cast<size_t>(i) * 12;
                    wr32(ro, 1);
                    wr32(ro + 4, 1024);
                    wr32(ro + 8, 0x90000000u);
                }
                const uint32_t total = static_cast<uint32_t>(8 + sp.size());
                sidx_box.resize(4);
                // The local wr32 helper captures `sp`; write the box header into sidx_box itself so the
                // boxes have a valid size and reach parse_sidx instead of being skipped as zero-sized.
                sidx_box.insert(sidx_box.end(), {'s', 'i', 'd', 'x'});
                sidx_box.insert(sidx_box.end(), sp.begin(), sp.end());
                wr_be32(sidx_box, 0, total);
            }
            const int boxes = 110;  // > 1.5M work at 4 ops/ref across successive boxes
            std::vector<uint8_t> bytes;
            const size_t moof_off = static_cast<size_t>(moofs[0].first);
            bytes.insert(bytes.end(), base.begin(), base.begin() + static_cast<ptrdiff_t>(moof_off));
            for (int i = 0; i < boxes; ++i) bytes.insert(bytes.end(), sidx_box.begin(), sidx_box.end());
            bytes.insert(bytes.end(), base.begin() + static_cast<ptrdiff_t>(moof_off), base.end());
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            mp4_test_set_work_ceiling(1500000);
            mp4_test_reset_counters();
            Mp4Index idx;
            bool hole = true;
            ReadResult r = drive_mp4(st, bytes, [&](Need& nn) { return idx.parse(st, nn); }, 500, 0, nullptr,
                                     &hole);
            if (r != ReadResult::Ready) std::printf("  H4 sidx continuation r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && hole);
            CHECK(idx.info().have_sidx);  // proves the crafted sidx boxes actually reached parse_sidx
            CHECK(mp4_test_work_yield_count() > 0);
            CHECK(mp4_test_total_work_ops() > 1500000);
            CHECK(mp4_test_peak_call_work_ops() <= 1500000);
            mp4_test_set_work_ceiling(0);
        }
    }

    // H4/M2: sparse fragment retries preserve validated scan/sample state; delivering one 8-byte
    // header/box at a time with 1,000 leading mdat boxes must not rebuild all samples on every fill.
    {
        AacFixture sf = synthetic_fixture(48000, 2, 5000);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 1;
        o.leading_mdat_boxes = 1000;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(sf, o, &ranges);
        CHECK(ranges.size() == 5000);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        mp4_test_reset_counters();
        bool hole = true;
        ReadResult r = drive_mp4(st, bytes, [&](Need& nn) { return idx.parse(st, nn); }, 5000, 8, nullptr,
                                 &hole);
        CHECK(r == ReadResult::Ready && hole);
        r = drive_mp4(st, bytes, [&](Need& nn) { return idx.validate_all(st, nn); }, 20000, 8, nullptr, &hole);
        if (r != ReadResult::Ready) std::printf("  H4 sparse retry r=%d err=%s work=%llu\n", (int)r,
                                                idx.last_error().c_str(),
                                                (unsigned long long)mp4_test_total_work_ops());
        CHECK(r == ReadResult::Ready && hole);
        CHECK(mp4_test_total_work_ops() < 200000);
        CHECK(mp4_test_peak_call_work_ops() <= mp4_test_default_work_ceiling());
        AccessUnit au;
        Need n;
        CHECK(idx.locate(st, 4000LL * 1024, au, n) == ReadResult::Ready);
        CHECK(au.offset == ranges[4000].first);
    }

    // H6/H7: 44.1 kHz parser/probe parity at resampling boundaries (10 AUs -> 11146; zero-padding
    // deferred tag delay 128 / original 1920 -> 2090).
    {
        AacFixture pl = synthetic_fixture(44100, 2, 10);
        Mp4Options po;
        po.fragmented = true;
        po.with_sidx = false;
        po.use_elst = false;
        po.zero_mvhd_duration = true;
        po.fragment_count = 2;
        auto pbytes = build_mp4(pl, po);
        ByteStore pst(static_cast<int64_t>(pbytes.size()));
        pst.write(0, pbytes.data(), pbytes.size());
        Mp4Index pidx;
        Need pn;
        CHECK(pidx.parse(pst, pn) == ReadResult::Ready);
        CHECK(pidx.validate_all(pst, pn) == ReadResult::Ready);
        CHECK(pidx.media_frames48() == 11146);
        CHECK(pidx.total_frames48() == 11146);
    }
    {
        AacFixture tg = synthetic_fixture(44100, 2, 2);
        tg.trim_delay_ticks = 128;
        tg.presentation_frames = 1920;
        Mp4Options to;
        to.fragmented = true;
        to.with_sidx = false;
        to.use_elst = false;
        to.use_itun = true;
        to.fragment_count = 2;
        auto tbytes = build_mp4(tg, to);
        ByteStore tst(static_cast<int64_t>(tbytes.size()));
        tst.write(0, tbytes.data(), tbytes.size());
        Mp4Index tidx;
        Need tn;
        CHECK(tidx.parse(tst, tn) == ReadResult::Ready);
        CHECK(tidx.validate_all(tst, tn) == ReadResult::Ready);
        CHECK(tidx.media_frames48() == 2090);
        CHECK(tidx.total_frames48() == 2090);
    }

    // M3: retained-index budget boundary (4,096 bytes, 100+62 AUs, no hints): successor-edge metadata
    // evicts reloadable detail instead of rejecting, and forward traversal / EOF / backward reload work.
    {
        AacFixture b = synthetic_fixture(48000, 2, 162);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts = {100, 62};
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(b, o, &ranges);
        CHECK(ranges.size() == 162);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        mp4_test_set_index_budget(4096);
        {
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            AccessUnit au;
            ReadResult r = idx.locate(st, 99LL * 1024, au, n);
            CHECK(r == ReadResult::Ready && au.offset == ranges[99].first);
            r = idx.next(st, au, n);
            if (r != ReadResult::Ready) std::printf("  M3 4096 forward r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && au.offset == ranges[100].first);
            r = idx.locate(st, 161LL * 1024, au, n);
            CHECK(r == ReadResult::Ready && au.offset == ranges[161].first);
            r = idx.next(st, au, n);
            CHECK(r == ReadResult::End);
            r = idx.locate(st, 99LL * 1024, au, n);
            if (r != ReadResult::Ready) std::printf("  M3 4096 backward reload r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && au.offset == ranges[99].first);
            r = idx.locate(st, 162LL * 1024 - 1, au, n);
            CHECK(r == ReadResult::Ready && au.offset == ranges[161].first);
        }
        mp4_test_set_index_budget(16ll << 20);
    }

    // M3: production 16 MiB boundary with 699,043 AUs across two fragments (699043*24 + 2*80 = 16,777,192
    // leaves 24 bytes, so the 64-byte successor edge must evict detail and allow reload backward).
    {
        AacFixture big = synthetic_fixture(48000, 2, 699043);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts = {349521, 349522};
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(big, o, &ranges);
        CHECK(ranges.size() == 699043);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        mp4_test_set_index_budget(16ll << 20);
        {
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            AccessUnit au;
            ReadResult r = idx.locate(st, 349520LL * 1024, au, n);
            if (r != ReadResult::Ready) std::printf("  M3 prod locate0 r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && au.offset == ranges[349520].first);
            r = idx.next(st, au, n);
            if (r != ReadResult::Ready) std::printf("  M3 prod forward r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && au.offset == ranges[349521].first);
            r = idx.locate(st, 699042LL * 1024, au, n);
            CHECK(r == ReadResult::Ready && au.offset == ranges[699042].first);
            r = idx.next(st, au, n);
            CHECK(r == ReadResult::End);
            r = idx.locate(st, 349520LL * 1024, au, n);
            if (r != ReadResult::Ready) std::printf("  M3 prod backward r=%d err=%s\n", (int)r,
                                                    idx.last_error().c_str());
            CHECK(r == ReadResult::Ready && au.offset == ranges[349520].first);
        }
        mp4_test_set_index_budget(16ll << 20);
    }
}

static void test_w3a_fix4_track() {
    using namespace xc;
    using namespace testmedia;
    const int64_t P = ByteStore::kPage;

    // H3: 700 KiB tail moov aligned at page 2, fed through next_fetch in <=128 KiB chunks before
    // readiness (no worker): header pin carries the whole box and unrelated pages are not evicted.
    {
        AacFixture f = synthetic_fixture(48000, 2, 24);
        Mp4Options o;
        o.tail_moov = true;
        o.moov_extra_bytes = 700 * 1024;
        auto base = build_mp4(f, o);
        auto moovs = top_level_boxes(base, "moov");
        CHECK(moovs.size() == 1);
        if (moovs.size() == 1) {
            const int64_t target = 2 * P;
            const int64_t cur = moovs[0].first;
            CHECK(cur < target);
            const int64_t pad_total = target - cur;
            CHECK(pad_total >= 8);
            std::vector<uint8_t> bytes;
            bytes.reserve(base.size() + static_cast<size_t>(pad_total));
            bytes.insert(bytes.end(), base.begin(), base.begin() + static_cast<ptrdiff_t>(cur));
            std::vector<uint8_t> fh(static_cast<size_t>(pad_total), 0);
            wr_be32(fh, 0, static_cast<uint32_t>(pad_total));
            std::memcpy(fh.data() + 4, "free", 4);
            bytes.insert(bytes.end(), fh.begin(), fh.end());
            bytes.insert(bytes.end(), base.begin() + static_cast<ptrdiff_t>(cur), base.end());
            auto new_moovs = top_level_boxes(bytes, "moov");
            CHECK(new_moovs.size() == 1 && new_moovs[0].first == target);
            auto sh = std::make_shared<Shared>();
            Track t(401, sh, static_cast<int64_t>(bytes.size()), 0, true);
            int steps = 0;
            int64_t fed_total = 0;
            for (; steps < 100; ++steps) {
                xc_track_info ti{};
                t.info(&ti);
                if (ti.header_ready || ti.error != 0) break;
                int64_t from = 0, to = 0;
                if (!t.next_fetch(128 * 1024, &from, &to)) break;
                CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(bytes.size()));
                CHECK(to - from <= 128 * 1024);
                CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                fed_total += to - from;
            }
            xc_track_info ti{};
            t.info(&ti);
            if (!ti.header_ready || ti.error != 0 || steps >= 40) {
                std::printf("  H3 tail-moov ready=%d err=%d steps=%d fed=%lld size=%zu\n", (int)ti.header_ready,
                            (int)ti.error, steps, (long long)fed_total, bytes.size());
            }
            CHECK(ti.header_ready && ti.error == 0);
            CHECK(steps < 40);
            CHECK(fed_total <= static_cast<int64_t>(bytes.size()));
            CHECK(ti.duration_samples >= fixture_frames48(f) && ti.duration_samples <= fixture_frames48(f) + 960);
        }
    }
    // H3: large (padded 300 KiB) sidx box through Track before readiness with bounded requests.
    {
        AacFixture f = synthetic_fixture(48000, 2, 24);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.use_elst = false;
        o.fragment_count = 1;
        o.sidx_pad_bytes = 300 * 1024;
        auto bytes = build_mp4(f, o);
        auto sidxs = top_level_boxes(bytes, "sidx");
        CHECK(sidxs.size() == 1 && sidxs[0].second - sidxs[0].first > 300 * 1024);
        auto sh = std::make_shared<Shared>();
        Track t(402, sh, static_cast<int64_t>(bytes.size()), 0, true);
        int steps = 0;
        for (; steps < 100; ++steps) {
            xc_track_info ti{};
            t.info(&ti);
            if (ti.header_ready || ti.error != 0) break;
            int64_t from = 0, to = 0;
            if (!t.next_fetch(128 * 1024, &from, &to)) break;
            CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(bytes.size()));
            CHECK(to - from <= 128 * 1024);
            CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
        }
        xc_track_info ti{};
        t.info(&ti);
        if (!ti.header_ready || ti.error != 0 || steps >= 40) {
            std::printf("  H3 sidx ready=%d err=%d steps=%d\n", (int)ti.header_ready, (int)ti.error, steps);
        }
        CHECK(ti.header_ready && ti.error == 0);
        CHECK(steps < 40);
    }
    // M1: page-zero + 191 resident pages; an unaligned page-sized feed must pre-reserve room before the
    // allocation so peak residency never exceeds 48 MiB.
    {
        AacFixture f = synthetic_fixture(48000, 2, 24);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 1;
        auto mp4 = build_mp4(f, o);
        auto moofs = top_level_boxes(mp4, "moof");
        CHECK(moofs.size() == 1);
        const int64_t content_len = 200 * P;
        auto sh = std::make_shared<Shared>();
        Track t(403, sh, content_len, 0, true);
        const size_t hdr_len = static_cast<size_t>(moofs[0].first + 8);
        CHECK(t.feed(0, mp4.data(), hdr_len) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0 && t.is_mp4());
        std::vector<uint8_t> page(static_cast<size_t>(P), 0x5A);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        track_test_reset_peak();
#endif
        for (int pg = 1; pg <= 191; ++pg) {
            CHECK(t.feed(static_cast<int64_t>(pg) * P, page.data(), page.size()) == XC_OK);
        }
        // Touches existing resident page 191 and allocates two new pages (192,193) before trimming.
        const int64_t off = 192 * P + 1000;
        CHECK(t.feed(off, page.data(), static_cast<size_t>(P)) == XC_OK);
        t.info(&ti);
        CHECK(ti.bytes_resident <= (48ll << 20));
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        const int64_t peak = track_test_peak_resident();
        if (peak > (48ll << 20)) std::printf("  M1 peak resident=%lld\n", (long long)peak);
        CHECK(peak <= (48ll << 20));
        CHECK(peak >= (48ll << 20));  // reached the cap legitimately before the unaligned write
#endif
    }
    // M4: 8 kHz unknown-duration capacity reaches exact 24h (4,147,200,000) instead of 4,147,000,000.
    {
        AacFixture f = synthetic_fixture(8000, 2, 2);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.use_itun = false;
        o.zero_mvhd_duration = true;
        o.implicit_default_samples = true;
        o.trex_default_size = static_cast<uint32_t>(f.aus[0].size());
        o.fragment_count = 1;
        auto mp4 = build_mp4(f, o);
        auto sh = std::make_shared<Shared>();
        Track t(404, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        CHECK(ti.duration_samples == 0);
        CHECK(t.orig.capacity() == 4147200000LL);
    }
    // L5: host WebM > 256 KiB fed back-to-front is preserved (pre-sniff far-page drop only for MP4 tracks).
    {
        int err = 0;
        OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
        CHECK(enc && err == OPUS_OK);
        std::vector<int16_t> silence(960 * 2, 0);
        uint8_t pkt[400];
        int pn = 0;
        if (enc) {
            pn = opus_encode(enc, silence.data(), 960, pkt, sizeof(pkt));
            opus_encoder_destroy(enc);
        }
        CHECK(pn > 0);
        std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                     0x80, 0xBB, 0, 0, 0, 0, 0};
        auto info = el(0x1549A966u, cat({uint_el(0x2AD7B1u, 1000000, 3), el(0x4489u, {0x41, 0xA0, 0, 0})}));
        auto track = el(0xAEu, cat({uint_el(0xD7u, 1, 1), uint_el(0x83u, 2, 1), el(0x86u, {'A', '_', 'O', 'P', 'U', 'S'}),
                                    el(0x63A2u, head), uint_el(0x56AAu, 6500000, 4)}));
        auto tracks = el(0x1654AE6Bu, track);
        std::vector<uint8_t> blk = {0x81, 0, 0, 0x80};
        blk.insert(blk.end(), pkt, pkt + std::max(1, pn));
        auto cluster = el(0x1F43B675u, cat({uint_el(0xE7u, 0, 1), el(0xA3u, blk)}));
        auto big_void = el(0xECu, std::vector<uint8_t>(300 * 1024, 0));
        auto segment = el(0x18538067u, cat({info, tracks, big_void, cluster}));
        auto file = cat({el(0x1A45DFA3u, {}), segment});
        CHECK(file.size() > 256 * 1024);
        auto sh = std::make_shared<Shared>();
        Track t(405, sh, static_cast<int64_t>(file.size()), 0, false);
        int64_t end = static_cast<int64_t>(file.size());
        while (end > 0) {
            const int64_t start = std::max<int64_t>(0, end - 64 * 1024);
            CHECK(t.feed(start, file.data() + start, static_cast<size_t>(end - start)) == XC_OK);
            end = start;
        }
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0 && ti.channels == 2 && ti.pre_skip == 312);
    }
    // H2/H12: distant following-mdat headers (>8 MiB and >48 MiB gaps) with eviction between every fill
    // must not cycle/refetch: validated fragment scan state persists across sparse Track fills.
    for (int64_t gap : {9ll * 1024 * 1024, 49ll * 1024 * 1024}) {
        AacFixture f = synthetic_fixture(48000, 2, 8);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.fragment_count = 1;
        o.multi_mdat = true;
        o.multi_mdat_gap = gap;
        o.unreferenced_trailing_mdat = true;
        o.leading_fragment_padding = ByteStore::kPage;  // moof outside page zero
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        // Make both resources >48 MiB so Track's real eviction policy runs between every fill (the 9 MiB
        // gap still exceeds the >8 MiB sparse-header threshold).
        if (static_cast<int64_t>(bytes.size()) <= (48ll << 20)) bytes.resize((48ll << 20) + (1ll << 20), 0);
        auto moofs = top_level_boxes(bytes, "moof");
        auto mdats = top_level_boxes(bytes, "mdat");
        CHECK(moofs.size() == 1 && moofs[0].first > ByteStore::kPage);
        CHECK(mdats.size() >= 2);
        CHECK(static_cast<int64_t>(bytes.size()) > gap);
        auto sh = std::make_shared<Shared>();
        Track t(406, sh, static_cast<int64_t>(bytes.size()), 0, true);
        bool done = false;
        int fills = 0;
        bool fetched_remote_mdat_header = false;
        int64_t remote_mdat_off = -1;
        if (!ranges.empty()) {
            for (const auto& md : mdats) {
                if (ranges.back().first >= md.first && ranges.back().first < md.second) {
                    remote_mdat_off = md.first;
                    break;
                }
            }
        }
        for (int steps = 0; steps < 4000; ++steps) {
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.error == 0);
            CHECK(ti.bytes_resident <= (48ll << 20));
            if (ti.error != 0) break;
            int64_t from = 0, to = 0;
            if (!t.next_fetch(256 * 1024, &from, &to)) {
                if (ti.header_ready) done = true;
                break;
            }
            CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(bytes.size()));
            if (intersects_any(ranges, from, to) && fetched_remote_mdat_header) {
                // The fragment metadata parsed far enough to address AU payloads only after the distant
                // following-mdat header was fetched and the pending scan resumed.
                done = true;
                break;
            }
            CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
            ++fills;
            if (remote_mdat_off >= 0 && from <= remote_mdat_off && to > remote_mdat_off) {
                fetched_remote_mdat_header = true;
            }
            // Real Track eviction between every fill (the active parser/decoder pin must keep the
            // currently pending header page, not force a refetch of the evicted moof).
            t.evict(0);
        }
        xc_track_info ti{};
        t.info(&ti);
        if (!done || ti.error != 0 || !fetched_remote_mdat_header) {
            std::printf("  H2 track gap=%lld done=%d err=%d fills=%d remote=%d dur=%lld\n", (long long)gap,
                        done ? 1 : 0, (int)ti.error, fills, fetched_remote_mdat_header ? 1 : 0,
                        (long long)ti.duration_samples);
        }
        CHECK(ti.error == 0);
        CHECK(done);
        CHECK(fetched_remote_mdat_header);
        CHECK(fills > 0 && fills < 200);
        sh->retirer.collect(~0ull, true);
    }
    // R4 integration: two-fragment >48 MiB resource with a 49 MiB inter-fragment gap. Fragment-1 AU
    // payload is retained when fed, then dropped by worker eviction at playhead 0; repeated feed/evict
    // stays bounded and never corrupts the fetch/decode pin or retention state.
    {
        AacFixture wf = synthetic_fixture(48000, 2, 400);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts = {100, 300};
        const int64_t base_pad = 49ll * 1024 * 1024;
        o.leading_fragment_padding = ByteStore::kPage;
        o.between_fragment_padding = base_pad;
        std::vector<std::pair<int64_t, int64_t>> r0;
        build_mp4(wf, o, &r0);
        CHECK(r0.size() == 400);
        const int64_t delta = (P - 2 - (r0[100].first % P) + P) % P;
        o.between_fragment_padding = base_pad + delta;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto mp4 = build_mp4(wf, o, &ranges);
        CHECK(ranges.size() == 400);
        CHECK(mp4.size() > static_cast<size_t>(48ll << 20));
        auto moofs = top_level_boxes(mp4, "moof");
        CHECK(moofs.size() == 2 && moofs[0].second < ranges[100].first);
        auto sh = std::make_shared<Shared>();
        Track t(407, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), static_cast<size_t>(moofs[0].second)) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        const int64_t f1a = ranges[100].first;
        const int64_t f1b = ranges.back().second;
        for (int round = 0; round < 8; ++round) {
            CHECK(t.feed(f1a, mp4.data() + f1a, static_cast<size_t>(f1b - f1a)) == XC_OK);
            uint8_t b = 0;
            CHECK(t.read_bytes(f1a, &b, 1) == 1);
            t.evict(0);
            CHECK(t.read_bytes(f1a, &b, 1) == 0);  // 49 MiB gap cannot be retained around playhead 0
            t.info(&ti);
            CHECK(ti.error == 0 && ti.bytes_resident <= (48ll << 20));
        }
        sh->retirer.collect(~0ull, true);
    }
    // R4 integration worker barrier: the role-specific current pass barrier must not be satisfied by an
    // idle next-slot worker pass, and rapid wake/barrier cycles must complete through notification.
    {
        Engine e(48000, 0);
        e.test_set_auto_housekeeping(false);
        auto t = make_pcm_track(e, std::vector<int16_t>(960 * 2, 0), 960);
        const uint64_t d_before = e.test_decoder_passes();
        local_test::decode_dispatch_gate_arm(true, kRoleCurrent);
        CHECK(e.set_track(t, 0) == XC_OK);
        const bool entered = local_test::decode_dispatch_gate_wait_entered(3000);
        CHECK(entered);
        const uint64_t c_before = e.test_current_passes();
        CHECK(e.test_wait_decoder_passes(d_before + 1, 3000));
        CHECK(e.test_current_passes() == c_before);
        local_test::decode_dispatch_gate_release();
        local_test::decode_dispatch_gate_arm(false, kRoleCurrent);
        CHECK(e.test_wait_current_passes(c_before + 1, 3000));
        for (int i = 0; i < 64; ++i) {
            const uint64_t p = e.test_current_passes();
            CHECK(t->feed(0, nullptr, 0) == XC_OK);
            CHECK(e.test_wait_current_passes(p + 1, 3000));
        }
        e.stop();
        e.set_track(nullptr, 0);
    }
}

static void test_w3a_fix6_webm() {
    using namespace xc;
    using namespace testmedia;
    namespace eb = xc::ebml;
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
    CHECK(enc && err == OPUS_OK);
    std::vector<std::vector<uint8_t>> pk;
    if (enc) {
        std::vector<int16_t> pcm(960 * 2, 0);
        for (int i = 0; i < 4; ++i) {
            for (int sm = 0; sm < 960; ++sm) {
                const double tt = (i * 960 + sm) / 48000.0;
                pcm[2 * sm] = pcm[2 * sm + 1] = static_cast<int16_t>(6000 * std::sin(2 * 3.14159265 * 440.0 * tt));
            }
            uint8_t buf[600];
            const int n = opus_encode(enc, pcm.data(), 960, buf, sizeof(buf));
            CHECK(n > 0);
            if (n > 0) pk.emplace_back(buf, buf + n);
        }
        opus_encoder_destroy(enc);
    }
    if (pk.size() != 4) return;
    const std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                       0x80, 0xBB, 0, 0, 0, 0, 0};
    auto info_el = [&](uint64_t scale, float dur_units) {
        uint32_t u = 0;
        std::memcpy(&u, &dur_units, 4);
        std::vector<uint8_t> db = {static_cast<uint8_t>(u >> 24), static_cast<uint8_t>(u >> 16),
                                   static_cast<uint8_t>(u >> 8), static_cast<uint8_t>(u)};
        return el(eb::kInfo, cat({uint_el(eb::kTimecodeScale, scale, 4), el(eb::kDuration, db)}));
    };
    auto tracks_el = [&]() {
        auto track = el(eb::kTrackEntry,
                        cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                             el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(eb::kCodecPrivate, head),
                             uint_el(eb::kCodecDelay, 6500000, 4)}));
        return el(eb::kTracks, track);
    };
    auto block_el = [&](int16_t rel, const std::vector<uint8_t>& p) {
        std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
        b.insert(b.end(), p.begin(), p.end());
        return el(eb::kSimpleBlock, b);
    };
    auto cluster_el = [&](int64_t tc_units, const std::vector<std::pair<int16_t, int>>& blks) {
        std::vector<uint8_t> body = uint_el(eb::kTimecode, static_cast<uint64_t>(tc_units), 4);
        for (const auto& b : blks) {
            auto e = block_el(b.first, pk[static_cast<size_t>(b.second)]);
            body.insert(body.end(), e.begin(), e.end());
        }
        return el(eb::kCluster, body);
    };
    auto unknown_cluster = [&](int64_t tc_units, const std::vector<std::pair<int16_t, int>>& blks) {
        std::vector<uint8_t> body = uint_el(eb::kTimecode, static_cast<uint64_t>(tc_units), 4);
        for (const auto& b : blks) {
            auto e = block_el(b.first, pk[static_cast<size_t>(b.second)]);
            body.insert(body.end(), e.begin(), e.end());
        }
        std::vector<uint8_t> ucl;
        put_id(ucl, eb::kCluster);
        ucl.push_back(0x01);
        for (int i = 0; i < 7; ++i) ucl.push_back(0xFF);
        ucl.insert(ucl.end(), body.begin(), body.end());
        return ucl;
    };
    auto decode_track = [&](const std::vector<uint8_t>& bytes, int64_t expected,
                            std::vector<int16_t>* pcm_out) -> bool {
        auto sh = std::make_shared<Shared>();
        Track t(900, sh, static_cast<int64_t>(bytes.size()), 0, false);
        if (t.feed(0, bytes.data(), bytes.size()) != XC_OK) return false;
        xc_track_info ti{};
        t.info(&ti);
        if (!ti.header_ready || ti.error != 0) return false;
        bool done = false;
        for (int i = 0; i < 300; ++i) {
            const bool worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
            t.info(&ti);
            if (ti.error != 0) break;
            if (ti.duration_samples == expected && t.orig.ready_run(0, expected) == expected &&
                t.orig.first_missing(0, expected) == expected) {
                done = true;
                break;
            }
            if (!worked) break;
        }
        t.info(&ti);
        if (done && pcm_out) {
            pcm_out->assign(static_cast<size_t>(expected) * 2, 0);
            t.orig.read(0, expected, pcm_out->data());
        }
        return done && ti.error == 0 && ti.duration_samples == expected;
    };
    auto track_rejects = [&](const std::vector<uint8_t>& bytes) -> bool {
        auto sh = std::make_shared<Shared>();
        Track t(901, sh, static_cast<int64_t>(bytes.size()), 0, false);
        const int rc = t.feed(0, bytes.data(), bytes.size());
        xc_track_info ti{};
        t.info(&ti);
        return rc != XC_OK || ti.error != 0 || !ti.header_ready;
    };

    // Finding 4 (M8): cluster Timecode=20 with relative block timecode -20 is a valid absolute zero.
    // Shared parse_cluster and playback must accept it identically to the equivalent non-negative fixture.
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        auto cn = cluster_el(20, {{-20, 0}, {0, 1}, {20, 2}});
        auto cz = cluster_el(0, {{0, 0}, {20, 1}, {40, 2}});
        auto neg = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cn}))});
        auto zero = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cz}))});
        ByteStore st(static_cast<int64_t>(neg.size()));
        st.write(0, neg.data(), neg.size());
        WebmHeader h;
        int64_t nf = 0, nt = 0;
        std::string e;
        CHECK(parse_header(st, &h, &nf, &nt, &e) == ParseResult::Done);
        CHECK(h.first_cluster > 0);
        if (h.first_cluster > 0) {
            std::vector<uint8_t> cb(neg.begin() + static_cast<ptrdiff_t>(h.first_cluster), neg.end());
            Cluster c;
            CHECK(parse_cluster(cb.data(), cb.size(), h, &c));
            CHECK(c.packets.size() == 3);
            if (c.packets.size() == 3) {
                CHECK(c.packets[0].start == -312);
                CHECK(c.packets[1].start == 960 - 312);
                CHECK(c.packets[2].start == 1920 - 312);
            }
        }
        const int64_t expected = 3 * 960 - 312;
        std::vector<int16_t> pn, pz;
        if (!decode_track(neg, expected, &pn)) std::printf("  fix6 negative-rel playback failed\n");
        CHECK(decode_track(neg, expected, &pn));
        CHECK(decode_track(zero, expected, &pz));
        CHECK(pn == pz);
    }

    // Finding 5 (H10/M8): Cues before Info use the final TimecodeScale, stay strictly ordered, and match
    // every physical cluster. Sparse fetching/decoding must select and play the correct clusters.
    {
        const uint64_t scale = 10000000ull;  // 10 ms per timecode unit
        auto info = info_el(scale, 4.0f);
        auto tracks = tracks_el();
        auto ca = cluster_el(0, {{0, 0}});   // 0 ms
        auto cb = cluster_el(2, {{0, 1}});   // 20 ms
        auto cp = [&](uint64_t t_units, uint64_t pos) {
            return el(eb::kCuePoint,
                      cat({uint_el(eb::kCueTime, t_units, 2),
                           el(eb::kCueTrackPositions,
                              cat({uint_el(0xF7, 1, 1), uint_el(0xF1, pos, 4)}))}));
        };
        auto cues_for = [&](uint64_t pa, uint64_t pb) {
            return el(eb::kCues, cat({cp(0, pa), cp(2, pb)}));
        };
        auto cues = cues_for(0, 0);
        const size_t base = cues.size() + info.size() + tracks.size();
        cues = cues_for(base, base + ca.size());
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tracks, ca, cb}))});
        ByteStore full(static_cast<int64_t>(bytes.size()));
        full.write(0, bytes.data(), bytes.size());
        WebmHeader h;
        int64_t nf = 0, nt = 0;
        std::string e;
        CHECK(parse_header(full, &h, &nf, &nt, &e) == ParseResult::Done);
        CHECK(h.clusters.size() == 2);
        if (h.clusters.size() == 2) {
            CHECK(h.clusters[0].time_ms == 0);
            CHECK(h.clusters[1].time_ms == 20);
        }
        const int64_t expected = 2 * 960 - 312;
        // Feed only the header (Cues + Info + Tracks); sparse next_fetch must discover and deliver clusters.
        const int64_t header_end = h.first_cluster;
        CHECK(header_end > 0);
        auto sh = std::make_shared<Shared>();
        Track t(902, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), static_cast<size_t>(header_end)) == XC_OK);
        bool done = false;
        int fetches = 0;
        for (int it = 0; it < 5000; ++it) {
            xc_track_info ti{};
            t.info(&ti);
            if (ti.error != 0) break;
            const bool worked = t.decode_some(0, expected + 960, 32, nullptr);
            t.info(&ti);
            if (ti.error != 0) break;
            if (ti.duration_samples == expected && t.orig.ready_run(0, expected) == expected &&
                t.orig.first_missing(0, expected) == expected) {
                done = true;
                break;
            }
            int64_t from = 0, to = 0;
            if (t.next_fetch(64, &from, &to)) {
                CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(bytes.size()));
                CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                ++fetches;
                continue;
            }
            if (!worked) break;
        }
        if (!done) {
            xc_track_info dbg{};
            t.info(&dbg);
            std::printf("  fix6 pre-Info cue sparse playback failed fetches=%d err=%d header=%d dur=%lld miss=%lld\n",
                        fetches, (int)dbg.error, (int)dbg.header_ready, (long long)dbg.duration_samples,
                        (long long)t.orig.first_missing(0, expected));
        }
        CHECK(done);
        CHECK(fetches > 1);

        // Missing/misleading/non-monotonic CueTime must be rejected by both probe/shared parser and Track.
        auto reject_case = [&](const std::vector<uint8_t>& b) {
            ByteStore st(static_cast<int64_t>(b.size()));
            st.write(0, b.data(), b.size());
            WebmHeader hh;
            int64_t a = 0, c = 0;
            std::string er;
            const ParseResult pr = parse_header(st, &hh, &a, &c, &er);
            CHECK(pr == ParseResult::Error);
            CHECK(track_rejects(b));
        };
        auto info1 = info_el(1000000, 60.0f);
        auto c1 = cluster_el(0, {{0, 0}});
        auto c2 = cluster_el(40, {{0, 1}});
        {
            auto mk_cues = [&](const std::vector<std::pair<bool, uint64_t>>& times, uint64_t pa, uint64_t pb) {
                std::vector<uint8_t> body;
                const uint64_t pos[2] = {pa, pb};
                for (size_t i = 0; i < times.size(); ++i) {
                    std::vector<uint8_t> pt = el(eb::kCueTrackPositions,
                                                 cat({uint_el(0xF7, 1, 1), uint_el(0xF1, pos[i], 4)}));
                    if (times[i].first) pt = cat({uint_el(eb::kCueTime, times[i].second, 2), pt});
                    body = cat({body, el(eb::kCuePoint, pt)});
                }
                return el(eb::kCues, body);
            };
            auto build = [&](const std::vector<std::pair<bool, uint64_t>>& times) {
                auto cues = mk_cues(times, 0, 0);
                const size_t base = cues.size() + info1.size() + tracks.size();
                cues = mk_cues(times, base, base + c1.size());
                return cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info1, tracks, c1, c2}))});
            };
            reject_case(build({{false, 0}, {true, 40}}));      // missing CueTime
            reject_case(build({{true, 0}, {true, 20}}));       // misleading (physical second is 40ms)
            reject_case(build({{true, 40}, {true, 0}}));       // non-monotonic
            // Sparse delivery: first header+cluster A arrives, then cluster B reveals the misleading CueTime.
            {
                auto cues = mk_cues({{true, 0}, {true, 20}}, 0, 0);
                const size_t base = cues.size() + info1.size() + tracks.size();
                cues = mk_cues({{true, 0}, {true, 20}}, base, base + c1.size());
                auto b = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info1, tracks, c1, c2}))});
                // EBML (12) + Segment id/size header (12) precede the Segment payload.
                const int64_t c2_off_exact = static_cast<int64_t>(el(eb::kEBML, {}).size()) + 12 +
                                             static_cast<int64_t>(base + c1.size());
                CHECK(c2_off_exact > 0 && c2_off_exact < static_cast<int64_t>(b.size()));
                auto sh = std::make_shared<Shared>();
                Track tr(904, sh, static_cast<int64_t>(b.size()), 0, false);
                CHECK(tr.feed(0, b.data(), static_cast<size_t>(c2_off_exact)) == XC_OK);
                xc_track_info ti{};
                tr.info(&ti);
                CHECK(ti.error == 0 && ti.header_ready);
                CHECK(tr.feed(c2_off_exact, b.data() + c2_off_exact,
                              b.size() - static_cast<size_t>(c2_off_exact)) != XC_OK);
                tr.info(&ti);
                CHECK(ti.error == XC_ERR_FORMAT);
            }
        }
    }

    // Finding 6 (H10): no-cue playback shares bounded structural cluster discovery: unknown-size cluster A
    // followed by cluster B, intervening metadata, and trailing Void/Tags all reach exact PCM endpoints.
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        auto ucl = unknown_cluster(0, {{0, 0}, {20, 1}});
        auto cb = cluster_el(40, {{0, 2}, {20, 3}});
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, ucl, cb}))});
        const int64_t expected = 4 * 960 - 312;
        auto sh = std::make_shared<Shared>();
        Track t(903, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        bool done = false;
        xc_track_info ti{};
        for (int i = 0; i < 200; ++i) {
            const bool worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
            t.info(&ti);
            if (ti.error != 0) break;
            if (ti.duration_samples == expected && t.orig.ready_run(0, expected) == expected &&
                t.orig.first_missing(0, expected) == expected) {
                done = true;
                break;
            }
            if (!worked) break;
        }
        if (!done) std::printf("  fix6 unknown-cluster A+B playback failed err=%d dur=%lld\n", (int)ti.error,
                               (long long)ti.duration_samples);
        CHECK(done && ti.error == 0);
        CHECK(ti.duration_samples == expected);
        CHECK(ti.clusters == 2);

        // Existing valid trailing Void/Tags fixtures (single and split clusters) must publish exact PCM.
        for (int split = 0; split < 2; ++split) {
            auto wb = probe_webm(false, false, false, true, split != 0);
            const int64_t exp = 3 * 960 - 312;
            std::vector<int16_t> pcm;
            if (!decode_track(wb, exp, &pcm)) {
                std::printf("  fix6 trailing-metadata playback split=%d failed\n", split);
            }
            CHECK(decode_track(wb, exp, &pcm));
        }
        // Intervening Void metadata between two known clusters with trailing Void/Tags.
        {
            auto ca = cluster_el(0, {{0, 0}, {20, 1}});
            auto c2 = cluster_el(40, {{0, 2}, {20, 3}});
            std::vector<uint8_t> vd = el(0xECu, std::vector<uint8_t>(16, 0));
            std::vector<uint8_t> tail = el(0xECu, std::vector<uint8_t>(8, 0));
            auto b2 = cat({el(eb::kEBML, {}),
                           el(eb::kSegment, cat({info, tracks, ca, vd, c2, tail}))});
            const int64_t exp = 4 * 960 - 312;
            std::vector<int16_t> pcm;
            CHECK(decode_track(b2, exp, &pcm));
        }
    }

    // Finding 7 (H11): shared playback enforces the same aggregate cue expansion limits and rejects large
    // physical-cluster/cue-count mismatches without unbounded expansion.
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        auto c1 = cluster_el(0, {{0, 0}});
        auto mk_cues = [&](size_t count, bool distinct_pos, uint64_t pos_base) {
            std::vector<uint8_t> body;
            for (size_t i = 0; i < count; ++i) {
                const uint64_t p = distinct_pos ? (pos_base + i) : pos_base;
                body = cat({body, el(eb::kCuePoint,
                                     cat({uint_el(eb::kCueTime, static_cast<uint64_t>(i), 2),
                                          el(eb::kCueTrackPositions,
                                             cat({uint_el(0xF7, 1, 1), uint_el(0xF1, p, 4)}))}))});
            }
            return el(eb::kCues, body);
        };
        // 20,000 CuePoints exceed the aggregate entry budget (4 entries/point); make segment long enough
        // for positions in range.
        {
            auto cues = mk_cues(20000, false, 0);
            auto pad = el(0xECu, std::vector<uint8_t>(1000, 0));
            auto bytes = cat({el(eb::kEBML, {}),
                              el(eb::kSegment, cat({info, tracks, cues, pad, c1}))});
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            WebmHeader h;
            int64_t a = 0, b = 0;
            std::string e;
            CHECK(parse_header(st, &h, &a, &b, &e) == ParseResult::Error);
            CHECK(track_rejects(bytes));
        }
        // One physical cluster but 6,000 in-range distinct cue entries (under the entry budget) must fail
        // the physical cluster-count/position match after bounded parsing.
        {
            auto pad = el(0xECu, std::vector<uint8_t>(50000, 0));
            // Segment layout: info, tracks, cues, pad, cluster. Position base within segment for cues.
            auto cues = mk_cues(6000, true, 0);
            // Positions just need to be in range; recompute cue positions to fit the physical cluster offset
            // by using positions 0..5999 (in range because segment length > 50000).
            const uint64_t cluster_pos = cues.size() + pad.size();  // approx; actual includes info/tracks
            (void)cluster_pos;
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cues, pad, c1}))});
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            WebmHeader h;
            int64_t a = 0, b = 0;
            std::string e;
            CHECK(parse_header(st, &h, &a, &b, &e) == ParseResult::Error);
            CHECK(track_rejects(bytes));
        }
        // Many physical clusters with one cue: physical scan must reject the count mismatch.
        {
            std::vector<uint8_t> many_clusters;
            const int nclusters = 4000;
            for (int i = 0; i < nclusters; ++i) {
                auto cl = cluster_el(0, {{0, 0}});
                many_clusters.insert(many_clusters.end(), cl.begin(), cl.end());
            }
            auto cp = el(eb::kCuePoint,
                         cat({uint_el(eb::kCueTime, 0, 2),
                              el(eb::kCueTrackPositions,
                                 cat({uint_el(0xF7, 1, 1), uint_el(0xF1, 0, 4)}))}));
            auto cues = el(eb::kCues, cp);
            const uint64_t base = cues.size() + info.size() + tracks.size();
            cp = el(eb::kCuePoint,
                    cat({uint_el(eb::kCueTime, 0, 2),
                         el(eb::kCueTrackPositions,
                            cat({uint_el(0xF7, 1, 1), uint_el(0xF1, base, 4)}))}));
            cues = el(eb::kCues, cp);
            auto bytes = cat({el(eb::kEBML, {}),
                              el(eb::kSegment, cat({info, tracks, cues, many_clusters}))});
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            WebmHeader h;
            int64_t a = 0, b = 0;
            std::string e;
            CHECK(parse_header(st, &h, &a, &b, &e) == ParseResult::Error);
            CHECK(track_rejects(bytes));
        }
    }
}

static void test_w3a_fix7_lacing() {
    using namespace xc;
    namespace eb = xc::ebml;
    WebmHeader h;
    h.track_number = 1;
    h.timecode_scale = 1000000;
    h.pre_skip = 312;
    h.channels = 2;

    auto append_v = [](std::vector<uint8_t>& a, const std::vector<uint8_t>& b) {
        a.insert(a.end(), b.begin(), b.end());
    };
    auto valid_frame = [](size_t sz) {
        std::vector<uint8_t> v(sz, 0);
        if (sz > 0) v[0] = 0xF8;  // valid 20 ms stereo Opus TOC (nb_samples 960)
        return v;
    };
    auto frames_payload = [&](const std::vector<size_t>& sizes) {
        std::vector<uint8_t> out;
        for (size_t sz : sizes) append_v(out, valid_frame(sz));
        return out;
    };
    auto payload_of = [&](const std::vector<std::vector<uint8_t>>& frames) {
        std::vector<uint8_t> out;
        for (const auto& f : frames) append_v(out, f);
        return out;
    };
    auto xiph_size = [](size_t sz) {
        std::vector<uint8_t> out;
        while (sz >= 255) {
            out.push_back(255);
            sz -= 255;
        }
        out.push_back(static_cast<uint8_t>(sz));  // required zero terminator for multiples of 255
        return out;
    };
    auto vint_bytes = [](uint64_t raw, int l) {
        std::vector<uint8_t> out(static_cast<size_t>(l), 0);
        uint64_t v = raw;
        for (int i = l - 1; i >= 0; --i) {
            out[static_cast<size_t>(i)] = static_cast<uint8_t>(v & 0xFF);
            v >>= 8;
        }
        out[0] = static_cast<uint8_t>(out[0] | (0x80u >> (l - 1)));
        return out;
    };
    // All-ones lace integers are legal (RFC 9559 / M9 review finding 1): 0xFF is unsigned 127
    // or signed delta +64 after the 1-byte bias of 63.
    auto uint_vint = [&](uint64_t value) {
        for (int l = 1; l <= 8; ++l) {
            const uint64_t max_raw = (uint64_t(1) << (7 * l)) - 1;
            if (value <= max_raw) return vint_bytes(value, l);
        }
        return std::vector<uint8_t>{};
    };
    auto signed_vint = [&](int64_t delta) {
        for (int l = 1; l <= 8; ++l) {
            const int64_t bias = (int64_t(1) << (7 * l - 1)) - 1;
            const uint64_t max_raw = (uint64_t(1) << (7 * l)) - 1;
            const int64_t max_delta = static_cast<int64_t>(max_raw) - bias;
            if (delta >= -bias && delta <= max_delta) {
                return vint_bytes(static_cast<uint64_t>(delta + bias), l);
            }
        }
        return std::vector<uint8_t>{};
    };
    auto fixed_body_sizes = [&](size_t count, size_t each) {
        std::vector<uint8_t> body;
        body.push_back(static_cast<uint8_t>(count - 1));
        append_v(body, frames_payload(std::vector<size_t>(count, each)));
        return body;
    };
    auto fixed_body_frames = [&](const std::vector<std::vector<uint8_t>>& frames) {
        std::vector<uint8_t> body;
        body.push_back(static_cast<uint8_t>(frames.size() - 1));
        append_v(body, payload_of(frames));
        return body;
    };
    auto xiph_body_sizes = [&](const std::vector<size_t>& sizes) {
        std::vector<uint8_t> body;
        body.push_back(static_cast<uint8_t>(sizes.size() - 1));
        for (size_t i = 0; i + 1 < sizes.size(); ++i) append_v(body, xiph_size(sizes[i]));
        append_v(body, frames_payload(sizes));
        return body;
    };
    auto xiph_body_frames = [&](const std::vector<std::vector<uint8_t>>& frames) {
        std::vector<uint8_t> body;
        body.push_back(static_cast<uint8_t>(frames.size() - 1));
        for (size_t i = 0; i + 1 < frames.size(); ++i) append_v(body, xiph_size(frames[i].size()));
        append_v(body, payload_of(frames));
        return body;
    };
    auto ebml_body_sizes = [&](const std::vector<size_t>& sizes) {
        std::vector<uint8_t> body;
        body.push_back(static_cast<uint8_t>(sizes.size() - 1));
        if (sizes.size() > 1) {
            append_v(body, uint_vint(sizes[0]));
            for (size_t i = 1; i + 1 < sizes.size(); ++i) {
                append_v(body, signed_vint(static_cast<int64_t>(sizes[i]) -
                                           static_cast<int64_t>(sizes[i - 1])));
            }
        }
        append_v(body, frames_payload(sizes));
        return body;
    };
    auto ebml_body_frames = [&](const std::vector<std::vector<uint8_t>>& frames) {
        std::vector<uint8_t> body;
        body.push_back(static_cast<uint8_t>(frames.size() - 1));
        if (frames.size() > 1) {
            append_v(body, uint_vint(frames[0].size()));
            for (size_t i = 1; i + 1 < frames.size(); ++i) {
                append_v(body, signed_vint(static_cast<int64_t>(frames[i].size()) -
                                           static_cast<int64_t>(frames[i - 1].size())));
            }
        }
        append_v(body, payload_of(frames));
        return body;
    };
    auto block_id_el = [&](uint32_t id, uint8_t lacing, const std::vector<uint8_t>& after_flags) {
        std::vector<uint8_t> b = {0x81, 0, 0, static_cast<uint8_t>(0x80 | ((lacing & 3) << 1))};
        append_v(b, after_flags);
        return el(id, b);
    };
    auto block_el = [&](uint8_t lacing, const std::vector<uint8_t>& after_flags) {
        return block_id_el(eb::kSimpleBlock, lacing, after_flags);
    };
    auto cluster_children = [&](const std::vector<std::vector<uint8_t>>& children) {
        std::vector<uint8_t> body = uint_el(eb::kTimecode, 0, 1);
        for (const auto& c : children) append_v(body, c);
        return el(eb::kCluster, body);
    };
    auto parse_cluster_bytes = [&](const std::vector<uint8_t>& bytes, Cluster* c) {
        *c = Cluster{};
        c->offset = 0;
        return parse_cluster(bytes.data(), bytes.size(), h, c);
    };
    auto parse_block_cluster = [&](uint8_t lacing, const std::vector<uint8_t>& body, Cluster* c) {
        return parse_cluster_bytes(cluster_children({block_el(lacing, body)}), c);
    };
    auto expect_frames = [&](uint8_t lacing, const std::vector<uint8_t>& body,
                             const std::vector<size_t>& expected) {
        Cluster c;
        const bool ok = parse_block_cluster(lacing, body, &c);
        CHECK(ok);
        CHECK(c.packets.size() == expected.size());
        if (!ok || c.packets.size() != expected.size()) return;
        for (size_t i = 0; i < expected.size(); ++i) {
            CHECK(c.packets[i].size == expected[i]);
            CHECK(c.packets[i].frames == 960);
            CHECK(c.packets[i].start == -312 + static_cast<int64_t>(i) * 960);
            if (i > 0) {
                CHECK(c.packets[i].offset ==
                      c.packets[i - 1].offset + static_cast<int64_t>(c.packets[i - 1].size));
            }
        }
        CHECK(c.packets.back().offset + static_cast<int64_t>(c.packets.back().size) == c.end);
    };
    auto expect_reject = [&](uint8_t lacing, const std::vector<uint8_t>& body) {
        Cluster c;
        const bool ok = parse_block_cluster(lacing, body, &c);
        CHECK(!ok);
        CHECK(c.packets.empty());
    };

    // Non-laced valid frame and empty payload rejection.
    expect_frames(0, frames_payload({7}), {7});
    expect_reject(0, {});

    // Fixed-size lacing (flag 2): exact divisibility, {3,3} with valid Opus frames, and aggregate limits.
    expect_frames(2, fixed_body_sizes(2, 3), {3, 3});
    expect_frames(2, fixed_body_sizes(3, 4), {4, 4, 4});
    {
        Cluster c;
        CHECK(parse_block_cluster(2, {1, 0xF8, 0, 0, 0xF8, 0, 0}, &c));
        CHECK(c.packets.size() == 2);
        if (c.packets.size() == 2) {
            CHECK(c.packets[0].size == 3 && c.packets[1].size == 3);
            CHECK(c.packets[0].frames == 960 && c.packets[1].frames == 960);
            CHECK(c.packets[0].start == -312 && c.packets[1].start == -312 + 960);
        }
        std::vector<uint8_t> indivisible{1};
        append_v(indivisible, valid_frame(3));
        append_v(indivisible, valid_frame(2));
        expect_reject(2, indivisible);
        expect_reject(2, {0});
        expect_reject(2, {});
    }

    // Xiph lacing (flag 1): continuation sizes, zero terminator, last frame derived and validated.
    expect_frames(1, xiph_body_sizes({3, 4}), {3, 4});
    expect_frames(1, xiph_body_sizes({300, 5, 7}), {300, 5, 7});
    expect_frames(1, xiph_body_sizes({255, 2}), {255, 2});
    expect_reject(1, {1, 255});
    expect_reject(1, {0});
    expect_reject(1, {0, 0xF8, 0, 0});
    {
        std::vector<uint8_t> empty_last{1, 3};
        append_v(empty_last, valid_frame(3));
        expect_reject(1, empty_last);
        std::vector<uint8_t> zero_size{1, 0};
        append_v(zero_size, frames_payload({4, 4}));
        expect_reject(1, zero_size);
        std::vector<uint8_t> over{2, 3, 5};
        append_v(over, frames_payload({7}));
        expect_reject(1, over);
        expect_reject(1, {1, 255, 255});
    }

    // EBML lacing (flag 3): unsigned first size, signed successive deltas, 0xFF boundaries.
    expect_frames(3, ebml_body_sizes({4, 6, 6, 9}), {4, 6, 6, 9});
    expect_frames(3, ebml_body_sizes({3, 4, 3, 3, 6}), {3, 4, 3, 3, 6});
    expect_frames(3, ebml_body_sizes({800, 500, 1000}), {800, 500, 1000});
    {
        CHECK(uint_vint(800) == (std::vector<uint8_t>{0x43, 0x20}));
        CHECK(signed_vint(-300) == (std::vector<uint8_t>{0x5E, 0xD3}));
        // 0xFF unsigned first size = 127.
        auto b127 = ebml_body_sizes({127, 5});
        CHECK(b127.size() > 2 && b127[1] == 0xFF);
        expect_frames(3, b127, {127, 5});
        // 0xFF signed delta = +64: first size 64 (0xC0), second 128, final 5.
        auto bdelta = ebml_body_sizes({64, 128, 5});
        CHECK(bdelta.size() > 3 && bdelta[1] == 0xC0 && bdelta[2] == 0xFF);
        expect_frames(3, bdelta, {64, 128, 5});
        // Negative delta boundary -63 encoded as raw 0 -> 0x80 (100 -> 37 -> 5).
        auto bneg = ebml_body_sizes({100, 37, 5});
        CHECK(bneg.size() > 3 && bneg[2] == 0x80);
        expect_frames(3, bneg, {100, 37, 5});
    }
    {
        std::vector<uint8_t> underflow{2};
        append_v(underflow, uint_vint(4));
        append_v(underflow, signed_vint(-10));
        append_v(underflow, frames_payload({10, 10}));
        expect_reject(3, underflow);
        std::vector<uint8_t> zero_first{1};
        append_v(zero_first, uint_vint(0));
        append_v(zero_first, frames_payload({4, 4}));
        expect_reject(3, zero_first);
        std::vector<uint8_t> zero_after_delta{2};
        append_v(zero_after_delta, uint_vint(4));
        append_v(zero_after_delta, signed_vint(-4));
        append_v(zero_after_delta, frames_payload({10, 10}));
        expect_reject(3, zero_after_delta);
        std::vector<uint8_t> over_payload{2};
        append_v(over_payload, uint_vint(4));
        append_v(over_payload, signed_vint(5));
        append_v(over_payload, frames_payload({4, 4}));
        expect_reject(3, over_payload);
        std::vector<uint8_t> huge{2};
        append_v(huge, uint_vint(4));
        append_v(huge, signed_vint(2000000));
        append_v(huge, frames_payload({10, 10}));
        expect_reject(3, huge);
        const int64_t max8_delta = (int64_t(1) << 55) - 1;
        std::vector<uint8_t> big_neg{2};
        append_v(big_neg, uint_vint(4));
        append_v(big_neg, signed_vint(-max8_delta));
        append_v(big_neg, frames_payload({10, 10}));
        expect_reject(3, big_neg);
        std::vector<uint8_t> big_pos{2};
        append_v(big_pos, uint_vint(4));
        append_v(big_pos, signed_vint(max8_delta));
        append_v(big_pos, frames_payload({10, 10}));
        expect_reject(3, big_pos);
        expect_reject(3, {1});
        expect_reject(3, {1, 0x40});
        expect_reject(3, {1, 0x00});
        expect_reject(3, {1, 0x84});
        std::vector<uint8_t> short_payload{1};
        append_v(short_payload, uint_vint(4));
        append_v(short_payload, std::vector<uint8_t>(3, 0));
        expect_reject(3, short_payload);
        std::vector<uint8_t> empty_last{1};
        append_v(empty_last, uint_vint(4));
        append_v(empty_last, std::vector<uint8_t>(4, 0));
        expect_reject(3, empty_last);
        // 0xFF first size 127 with insufficient payload must reject, and a 0xFF delta is valid only in-range.
        std::vector<uint8_t> ones_first{1, 0xFF};
        append_v(ones_first, frames_payload({4, 4}));
        expect_reject(3, ones_first);
        std::vector<uint8_t> ones_delta{2};
        append_v(ones_delta, uint_vint(4));
        ones_delta.push_back(0xFF);
        append_v(ones_delta, frames_payload({4, 68, 132}));
        expect_frames(3, ones_delta, {4, 68, 132});
    }

    // Lacing declared frame count < 2 is rejected in every lacing mode.
    for (uint8_t flag : {uint8_t(1), uint8_t(2), uint8_t(3)}) {
        expect_reject(flag, {0, 0xF8, 0, 0, 0xF8, 0, 0});
        expect_reject(flag, {});
    }

    // Truncated cluster/block structures, invalid Opus durations, BlockGroup parity.
    {
        auto good_cluster = cluster_children({block_el(2, fixed_body_sizes(2, 3))});
        Cluster c;
        Cluster tmp;
        CHECK(parse_cluster_bytes(good_cluster, &tmp));
        std::vector<uint8_t> truncated(good_cluster.begin(), good_cluster.end() - 1);
        CHECK(!parse_cluster_bytes(truncated, &c));
        CHECK(c.packets.empty());
        std::vector<uint8_t> short_block_data{0x81, 0, 0};
        auto short_block = el(eb::kSimpleBlock, short_block_data);
        CHECK(!parse_cluster_bytes(cluster_children({short_block}), &c));
        std::vector<uint8_t> bad_body = uint_el(eb::kTimecode, 0, 1);
        bad_body.push_back(0xE7);
        bad_body.push_back(0x81);  // truncated Timecode payload
        auto bad_cluster_bytes = el(eb::kCluster, bad_body);
        CHECK(!parse_cluster_bytes(bad_cluster_bytes, &c));
        CHECK(c.packets.empty());

        // Invalid Opus duration (negative nb_samples): non-laced and laced, first and later frame.
        const std::vector<uint8_t> bad_pkt = {0x77, 0x9B, 0x3F};
        expect_reject(0, bad_pkt);
        expect_reject(2, fixed_body_frames({valid_frame(3), bad_pkt}));
        expect_reject(2, fixed_body_frames({bad_pkt, valid_frame(3)}));
        expect_reject(1, xiph_body_frames({valid_frame(3), bad_pkt}));
        expect_reject(3, ebml_body_frames({valid_frame(4), bad_pkt}));
    }
    {
        // BlockGroup: valid 2-frame Xiph Block; malformed divisibility/empty/duplicate/unknown-child reject;
        // another-track block is ignored while the audio block is parsed.
        auto bg_block = block_id_el(eb::kBlock, 1, xiph_body_sizes({3, 4}));
        auto bg = el(eb::kBlockGroup, bg_block);
        Cluster cb2;
        CHECK(parse_cluster_bytes(cluster_children({bg}), &cb2));
        CHECK(cb2.packets.size() == 2);
        if (cb2.packets.size() == 2) {
            CHECK(cb2.packets[0].size == 3 && cb2.packets[1].size == 4);
            CHECK(cb2.packets[0].frames == 960 && cb2.packets[1].frames == 960);
            CHECK(cb2.packets[0].start == -312 && cb2.packets[1].start == 648);
        }
        auto bad_bg = el(eb::kBlockGroup, block_id_el(eb::kBlock, 2, std::vector<uint8_t>{1, 2, 3, 4, 5, 6}));
        Cluster c;
        CHECK(!parse_cluster_bytes(cluster_children({bad_bg}), &c));
        CHECK(c.packets.empty());
        auto empty_bg = el(eb::kBlockGroup, std::vector<uint8_t>{});
        CHECK(!parse_cluster_bytes(cluster_children({empty_bg}), &c));
        auto dup_bg = el(eb::kBlockGroup, cat({block_id_el(eb::kBlock, 2, fixed_body_sizes(2, 3)),
                                                block_id_el(eb::kBlock, 2, fixed_body_sizes(2, 3))}));
        CHECK(!parse_cluster_bytes(cluster_children({dup_bg}), &c));
        auto unknown_bg = el(eb::kBlockGroup, cat({block_id_el(eb::kBlock, 2, fixed_body_sizes(2, 3)),
                                                   el(0x1254C367u, {})}));
        CHECK(!parse_cluster_bytes(cluster_children({unknown_bg}), &c));
        std::vector<uint8_t> other = {0x82, 0, 0, 0x80, 0xAA};
        std::vector<uint8_t> mixed_children;
        append_v(mixed_children, el(eb::kSimpleBlock, other));
        append_v(mixed_children, block_el(2, fixed_body_sizes(2, 3)));
        Cluster mixed;
        CHECK(parse_cluster_bytes(cluster_children({mixed_children}), &mixed));
        CHECK(mixed.packets.size() == 2);
    }

    // Dense amplification bounds: 4096-packet cluster cap checked before insertion, and 16 MiB payload
    // total includes the final laced frame (fixed and EBML paths).
    {
        const auto block256 = block_el(2, fixed_body_sizes(256, 3));
        std::vector<std::vector<uint8_t>> children;
        for (int i = 0; i < 16; ++i) children.push_back(block256);
        Cluster c;
        CHECK(parse_cluster_bytes(cluster_children(children), &c));
        CHECK(c.packets.size() == 4096);
        if (!c.packets.empty()) {
            CHECK(c.packets[0].start == -312);
            CHECK(c.packets.back().frames == 960);
        }
        children.push_back(block_el(2, fixed_body_sizes(2, 3)));
        Cluster c2;
        CHECK(!parse_cluster_bytes(cluster_children(children), &c2));
        CHECK(c2.packets.empty());
    }
    {
        // Fixed lacing must not bypass the complete 16 MiB payload aggregate bound.
        std::vector<uint8_t> huge_payload(17u * kWebmMaxLacedFrameBytes, 0);
        std::vector<uint8_t> body{16};  // 17 equal frames of 1 MiB
        append_v(body, huge_payload);
        expect_reject(2, body);
    }
    {
        // EBML lacing: 16 x 1 MiB frames plus a 1-byte final frame = 16 MiB + 1 rejects; the old parser
        // checked only the first count-1 frames and would miss the final frame.
        std::vector<uint8_t> body{16};
        append_v(body, uint_vint(kWebmMaxLacedFrameBytes));
        for (int i = 0; i < 15; ++i) body.push_back(0xBF);  // zero signed delta
        std::vector<uint8_t> payload(16u * kWebmMaxLacedFrameBytes + 1, 0);
        append_v(body, payload);
        expect_reject(3, body);
    }

    // Playback agreement: real Opus-encoded packets in fixed/Xiph/EBML laced blocks decode bit-exactly to
    // the same PCM as the equivalent non-laced blocks through Track; sample starts/durations match.
    {
        int err = 0;
        OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
        CHECK(enc && err == OPUS_OK);
        std::vector<std::vector<uint8_t>> pks;
        if (enc) {
            std::vector<int16_t> pcm(960 * 2, 0);
            for (int i = 0; i < 3; ++i) {
                for (int sm = 0; sm < 960; ++sm) {
                    const double tt = (i * 960 + sm) / 48000.0;
                    pcm[2 * sm] = pcm[2 * sm + 1] =
                        static_cast<int16_t>(5000 * std::sin(2 * 3.14159265 * (440.0 + 55.0 * i) * tt));
                }
                uint8_t buf[600];
                const int n = opus_encode(enc, pcm.data(), 960, buf, sizeof(buf));
                CHECK(n > 0);
                if (n > 0) pks.emplace_back(buf, buf + n);
            }
            opus_encoder_destroy(enc);
        }
        CHECK(pks.size() == 3);
        if (pks.size() == 3) {
            const std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                               0x80, 0xBB, 0, 0, 0, 0, 0};
            auto info = el(eb::kInfo, cat({uint_el(eb::kTimecodeScale, 1000000, 3),
                                           el(eb::kDuration, {0x42, 0x70, 0, 0})}));
            auto track_box = el(eb::kTrackEntry,
                                cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                                     el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}),
                                     el(eb::kCodecPrivate, head), uint_el(eb::kCodecDelay, 6500000, 4)}));
            auto tracks = el(eb::kTracks, track_box);
            auto make_webm = [&](const std::vector<uint8_t>& cluster) {
                auto seg = el(eb::kSegment, cat({info, tracks, cluster}));
                return cat({el(eb::kEBML, {}), seg});
            };
            auto simple_block = [&](int16_t rel, const std::vector<uint8_t>& frame) {
                std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8),
                                          static_cast<uint8_t>(rel & 0xFF), 0x80};
                append_v(b, frame);
                return el(eb::kSimpleBlock, b);
            };
            auto decode = [&](const std::vector<uint8_t>& bytes, int64_t expected,
                              std::vector<int16_t>* out) -> bool {
                auto sh = std::make_shared<Shared>();
                Track t(951, sh, static_cast<int64_t>(bytes.size()), 0, false);
                if (t.feed(0, bytes.data(), bytes.size()) != XC_OK) return false;
                xc_track_info ti{};
                t.info(&ti);
                if (!ti.header_ready || ti.error != 0) return false;
                bool done = false;
                for (int i = 0; i < 300; ++i) {
                    const bool worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
                    t.info(&ti);
                    if (ti.error != 0) break;
                    if (ti.duration_samples == expected && t.orig.ready_run(0, expected) == expected &&
                        t.orig.first_missing(0, expected) == expected) {
                        done = true;
                        break;
                    }
                    if (!worked) break;
                }
                t.info(&ti);
                if (done && out) {
                    out->assign(static_cast<size_t>(expected) * 2, 0);
                    t.orig.read(0, expected, out->data());
                }
                return done && ti.error == 0 && ti.duration_samples == expected;
            };
            auto decode_budget = [&](const std::vector<uint8_t>& bytes, int64_t expected,
                                     int max_packets) -> bool {
                auto sh = std::make_shared<Shared>();
                Track t(953, sh, static_cast<int64_t>(bytes.size()), 0, false);
                if (t.feed(0, bytes.data(), bytes.size()) != XC_OK) return false;
                xc_track_info ti{};
                t.info(&ti);
                if (!ti.header_ready || ti.error != 0) return false;
                bool done = false;
                for (int i = 0; i < 400; ++i) {
                    const bool worked = t.decode_some(0, 48000ll * 60, max_packets, nullptr);
                    t.info(&ti);
                    if (ti.error != 0) break;
                    if (ti.duration_samples == expected && t.orig.ready_run(0, expected) == expected &&
                        t.orig.first_missing(0, expected) == expected) {
                        done = true;
                        break;
                    }
                    if (!worked) break;
                }
                t.info(&ti);
                return done && ti.error == 0 && ti.duration_samples == expected;
            };
            const int64_t expected = 3 * 960 - 312;
            // Baseline non-laced cluster with the same three packets at 0/20/40 ms.
            std::vector<uint8_t> baseline_children;
            for (int i = 0; i < 3; ++i) {
                append_v(baseline_children, simple_block(static_cast<int16_t>(i * 20), pks[i]));
            }
            auto baseline_webm =
                make_webm(cluster_children({std::vector<uint8_t>(baseline_children)}));
            std::vector<int16_t> baseline_pcm;
            CHECK(decode(baseline_webm, expected, &baseline_pcm));
            bool any_nonzero = false;
            for (int16_t v : baseline_pcm) any_nonzero = any_nonzero || v != 0;
            CHECK(any_nonzero);

            std::vector<std::vector<uint8_t>> laced_cases;
            // fixed: repeat one encoded packet so all frame sizes are equal
            laced_cases.push_back(
                cluster_children({block_el(2, fixed_body_frames({pks[0], pks[0], pks[0]}))}));
            // Xiph and EBML: variable sizes from the real encoded packets.
            laced_cases.push_back(cluster_children({block_el(1, xiph_body_frames(pks))}));
            laced_cases.push_back(cluster_children({block_el(3, ebml_body_frames(pks))}));
            for (size_t ci = 0; ci < laced_cases.size(); ++ci) {
                Cluster parsed;
                CHECK(parse_cluster_bytes(laced_cases[ci], &parsed));
                CHECK(parsed.packets.size() == 3);
                if (parsed.packets.size() == 3) {
                    for (size_t i = 0; i < 3; ++i) {
                        CHECK(parsed.packets[i].frames == 960);
                        CHECK(parsed.packets[i].start == -312 + static_cast<int64_t>(i) * 960);
                    }
                    CHECK(parsed.packets[0].size == pks[0].size());
                    CHECK(parsed.packets[1].size == (ci == 0 ? pks[0].size() : pks[1].size()));
                    CHECK(parsed.packets[2].size == (ci == 0 ? pks[0].size() : pks[2].size()));
                }
                auto webm = make_webm(laced_cases[ci]);
                std::vector<int16_t> pcm;
                if (!decode(webm, expected, &pcm)) {
                    std::printf("  fix7 laced playback case %zu failed\n", ci);
                }
                CHECK(decode(webm, expected, &pcm));
                // For fixed lacing the baseline must repeat the same packet.
                if (ci == 0) {
                    std::vector<uint8_t> fixed_base;
                    for (int i = 0; i < 3; ++i) {
                        append_v(fixed_base, simple_block(static_cast<int16_t>(i * 20), pks[0]));
                    }
                    std::vector<int16_t> fixed_pcm;
                    CHECK(decode(make_webm(cluster_children({fixed_base})), expected, &fixed_pcm));
                    CHECK(pcm == fixed_pcm);
                } else {
                    CHECK(pcm == baseline_pcm);
                }
            }
            // RFC 9559 section 5.1.3.5.7: 30 ms DiscardPadding applies to the complete Block and must
            // distribute backwards across all three laced packets (960 + 480 frames), preserving the
            // last presented endpoint at 1128 frames for fixed, Xiph and EBML lacing.
            for (size_t ci = 0; ci < laced_cases.size(); ++ci) {
                const uint8_t lacing = ci == 0 ? uint8_t(2) : (ci == 1 ? uint8_t(1) : uint8_t(3));
                std::vector<uint8_t> body = ci == 0 ? fixed_body_frames({pks[0], pks[0], pks[0]})
                                           : ci == 1 ? xiph_body_frames(pks)
                                                     : ebml_body_frames(pks);
                auto bg = el(eb::kBlockGroup,
                             cat({block_id_el(eb::kBlock, lacing, body),
                                  uint_el(eb::kDiscardPadding, 30000000ull, 8)}));
                auto padded_cluster = cluster_children({bg});
                Cluster parsed;
                CHECK(parse_cluster_bytes(padded_cluster, &parsed));
                CHECK(parsed.packets.size() == 3);
                if (parsed.packets.size() == 3) {
                    CHECK(parsed.packets[0].trim_end == 0);
                    CHECK(parsed.packets[1].trim_end == 480);
                    CHECK(parsed.packets[2].trim_end == 960);
                    CHECK(parsed.packets[0].start == -312);
                    CHECK(parsed.packets[1].start == 648);
                    CHECK(parsed.packets[2].start == 1608);
                }
                const int64_t expected_pad = 3 * 960 - 312 - 1440;
                std::vector<int16_t> padded_pcm;
                if (!decode(make_webm(padded_cluster), expected_pad, &padded_pcm)) {
                    std::printf("  fix7 cross-packet padding case %zu failed\n", ci);
                }
                CHECK(decode(make_webm(padded_cluster), expected_pad, &padded_pcm));
                // H3b: max_packets splits the trimmed laced BlockGroup across calls; trailing fully
                // trimmed packets must stay sequential instead of looping forever.
                if (!decode_budget(make_webm(padded_cluster), expected_pad, 2)) {
                    std::printf("  fix9 split laced padding case %zu max_packets=2 failed\n", ci);
                }
                CHECK(decode_budget(make_webm(padded_cluster), expected_pad, 2));
                std::vector<int16_t> full_pcm;
                CHECK(decode(make_webm(laced_cases[ci]), 3 * 960 - 312, &full_pcm));
                std::vector<int16_t> expect_pcm(full_pcm.begin(),
                                                full_pcm.begin() + static_cast<ptrdiff_t>(expected_pad * 2));
                CHECK(padded_pcm == expect_pcm);
            }
            // H3b: 30 x 20 ms fixed-laced BlockGroup with 550 ms DiscardPadding under kRoleNext's real
            // max_packets=25 budget (27 trailing full trims + 1 partial; 2088 presented frames).
            {
                std::vector<std::vector<uint8_t>> frames(30, pks[0]);
                auto bg = el(eb::kBlockGroup,
                             cat({block_id_el(eb::kBlock, 2, fixed_body_frames(frames)),
                                  uint_el(eb::kDiscardPadding, 550000000ull, 8)}));
                auto padded_cluster = cluster_children({bg});
                Cluster parsed;
                CHECK(parse_cluster_bytes(padded_cluster, &parsed));
                CHECK(parsed.packets.size() == 30);
                const int64_t expected_pad = 30 * 960 - 312 - 26400;
                CHECK(expected_pad == 2088);
                if (!decode_budget(make_webm(padded_cluster), expected_pad, 25)) {
                    std::printf("  fix9 split laced padding 30x20ms max_packets=25 failed\n");
                }
                CHECK(decode_budget(make_webm(padded_cluster), expected_pad, 25));
            }
            // H3b: mid-stream DiscardPadding leaves an unfillable presented hole; the following
            // presenting packet must publish XC_ERR_FORMAT instead of resetting/re-decoding forever.
            {
                auto bg = el(eb::kBlockGroup,
                             cat({block_id_el(eb::kBlock, 0, pks[0]),
                                  uint_el(eb::kDiscardPadding, 10000000ull, 8)}));
                auto mid_cluster = cluster_children({bg, simple_block(20, pks[0])});
                auto bytes = make_webm(mid_cluster);
                auto sh = std::make_shared<Shared>();
                Track t(954, sh, static_cast<int64_t>(bytes.size()), 0, false);
                CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
                xc_track_info ti{};
                int calls = 0;
                for (; calls < 32; ++calls) {
                    const bool worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
                    t.info(&ti);
                    if (ti.error != 0) break;
                    if (!worked) break;
                }
                if (ti.error != XC_ERR_FORMAT || calls >= 32) {
                    std::printf("  fix9 mid-stream DiscardPadding calls=%d err=%d miss=%lld\n", calls,
                                (int)ti.error, (long long)t.orig.first_missing(0, 168));
                }
                CHECK(calls < 32);
                CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
                CHECK(t.orig.first_missing(0, 168) == 168);
            }
        }
    }

    // Malformed block between valid audio and a later healthy cluster: terminal XC_ERR_FORMAT, and
    // host_decode returns without stalling (does not silently skip the malformed cluster).
    {
        const std::vector<uint8_t> f3 = valid_frame(3);
        auto cl_a = cluster_children({block_el(2, fixed_body_frames({f3, f3}))});
        // Cluster B has one valid block then a malformed fixed-lacing block (count byte 0).
        auto cl_b = cluster_children({block_el(2, fixed_body_frames({f3, f3})),
                                      block_el(2, {0, 0xF8, 0, 0})});
        auto cl_c = cluster_children({block_el(2, fixed_body_frames({f3, f3}))});
        const std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                           0x80, 0xBB, 0, 0, 0, 0, 0};
        auto info = el(eb::kInfo, cat({uint_el(eb::kTimecodeScale, 1000000, 3),
                                       el(eb::kDuration, {0x42, 0x70, 0, 0})}));
        auto track_box = el(eb::kTrackEntry,
                            cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                                 el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}),
                                 el(eb::kCodecPrivate, head), uint_el(eb::kCodecDelay, 6500000, 4)}));
        auto tracks = el(eb::kTracks, track_box);
        std::vector<uint8_t> body;
        append_v(body, info);
        append_v(body, tracks);
        append_v(body, cl_a);
        append_v(body, cl_b);
        append_v(body, cl_c);
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, body)});
        auto sh = std::make_shared<Shared>();
        Track t(952, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        for (int i = 0; i < 40; ++i) {
            if (!t.decode_some(0, 48000ll * 60, 64, nullptr)) break;
        }
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.error == XC_ERR_FORMAT);
        CHECK(t.has_error());
        const int64_t miss = t.host_decode(0, 48000ll * 60, 64);
        CHECK(miss >= 0);  // returns boundedly rather than looping over later healthy packets
        t.info(&ti);
        CHECK(ti.error == XC_ERR_FORMAT);
    }
}

static void test_w3a_fix8_review() {
    using namespace xc;
    using namespace testmedia;
    namespace eb = xc::ebml;

    // Finding 2 (H4/M2): exhausted predecessor must not reload sample detail after a successor parse
    // suspends on missing bytes under memory pressure (the reload would clear the successor's pending state).
    {
        AacFixture f = synthetic_fixture(48000, 2, 280);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts = {140, 140};
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        CHECK(ranges.size() == 280);
        auto moofs = top_level_boxes(bytes, "moof");
        CHECK(moofs.size() == 2);
        auto hits_moof = [&](int64_t a, int64_t b) {
            return (a < moofs[0].second && b > moofs[0].first) ||
                   (a < moofs[1].second && b > moofs[1].first);
        };
        const int64_t budget = 4096;
        mp4_test_set_index_budget(budget);
        for (int mode = 0; mode < 2; ++mode) {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            fill_bytes(st, bytes, 0, moofs[1].second);  // everything through B's moof, no B mdat header
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            ReadResult r = ReadResult::Invalid;
            if (mode == 0) {
                AccessUnit au;
                r = idx.locate_media_tick(st, 139LL * 1024, au, n);
                CHECK(r == ReadResult::Ready && au.offset == ranges[139].first);
                r = idx.next(st, au, n);
                CHECK(r == ReadResult::NeedBytes && n.valid());
            } else {
                int64_t ma = -1, mb = -1;
                r = idx.first_missing(st, 139LL * 1024, 145LL * 1024, &ma, &mb, n);
                CHECK(r == ReadResult::NeedBytes && n.valid());
            }
            CHECK(!hits_moof(n.from, n.to));  // suspended on the following mdat, not a moof header
            CHECK(idx.retained_index_bytes_for_test() <= budget);
            // Evict both moof headers after the successor parse suspended: resuming from retained state
            // must not request either moof header again.
            st.forget(moofs[0].first, moofs[0].second);
            st.forget(moofs[1].first, moofs[1].second);
            fill_bytes(st, bytes, n.from, n.to);
            bool done = false;
            AccessUnit au_out;
            for (int it = 0; it < 32 && !done; ++it) {
                Need nn{};
                if (mode == 0) {
                    r = idx.next(st, au_out, nn);
                    if (r == ReadResult::Ready) {
                        done = au_out.offset == ranges[140].first;
                        break;
                    }
                } else {
                    int64_t ma = -1, mb = -1;
                    r = idx.first_missing(st, 139LL * 1024, 145LL * 1024, &ma, &mb, nn);
                    if (r == ReadResult::Ready) {
                        if (ma != ranges[140].first || mb != ranges[146].first) {
                            std::printf("  fix8 first_missing range got=%lld..%lld want=%lld..%lld\n",
                                        (long long)ma, (long long)mb, (long long)ranges[140].first,
                                        (long long)ranges[146].first);
                        }
                        CHECK(ma == ranges[140].first && mb == ranges[146].first);
                        done = true;
                        break;
                    }
                }
                if (r == ReadResult::Yield) continue;
                if (r == ReadResult::NeedBytes) {
                    CHECK(nn.valid());
                    CHECK(!hits_moof(nn.from, nn.to));  // no moof reread after suspension/eviction
                    fill_bytes(st, bytes, nn.from, nn.to);
                    continue;
                }
                break;
            }
            if (!done) std::printf("  fix8 successor suspension mode=%d r=%d err=%s\n", mode, (int)r,
                                   idx.last_error().c_str());
            CHECK(done);
            CHECK(idx.retained_index_bytes_for_test() <= budget);
        }
        mp4_test_set_index_budget(16ll << 20);
    }

    // Regression (fix8 follow-up): normal MP4 next_fetch/evicted-AU refetch and long-stream edit preload
    // must still discover missing audio AUs after header/full-prefix states.
    {
        AacFixture f = synthetic_fixture(48000, 2, 60);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = true;
        o.split_truns = true;
        o.fragment_count = 6;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        auto sh = std::make_shared<Shared>();
        Track t(963, sh, static_cast<int64_t>(bytes.size()), 0, true);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        const int au_idx = 30;
        const auto ar = ranges[static_cast<size_t>(au_idx)];
        t.forget_bytes_for_test(ar.first, ar.second);
        t.set_role_position_and_bump(t.op_role(), static_cast<int64_t>(au_idx) * 1024 + 10);
        bool refetched = false;
        int loops = 0;
        for (int k = 0; k < 1000; ++k) {
            int64_t from = 0, to = 0;
            if (!t.next_fetch(4096, &from, &to)) break;
            if (from < ar.second && to > ar.first) refetched = true;
            CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
            ++loops;
        }
        CHECK(refetched);
        CHECK(loops > 0 && loops < 50);
    }
    {
        AacFixture f = synthetic_fixture(48000, 2, 120);
        f.trim_delay_ticks = 128;
        f.presentation_frames = 30000;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = true;
        o.fragment_count = 1;
        o.between_fragment_padding = 49ll * 1024 * 1024;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        auto sh = std::make_shared<Shared>();
        Track t(964, sh, static_cast<int64_t>(bytes.size()), 0, true);
        t.set_fetch_limit_ms(30000);
        int64_t fed = 0;
        bool fetched_audio = false;
        int steps = 0;
        for (; steps < 20000; ++steps) {
            int64_t from = 0, to = 0;
            if (!t.next_fetch(128 * 1024, &from, &to)) break;
            if (intersects_any(ranges, from, to)) fetched_audio = true;
            CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
            fed += to - from;
        }
        xc_track_info ti{};
        t.info(&ti);
        if (!fetched_audio || fed >= 2ll * 1024 * 1024) {
            std::printf("  fix8 follow-up preload steps=%d fed=%lld audio=%d err=%d\n", steps, (long long)fed,
                        fetched_audio ? 1 : 0, (int)ti.error);
        }
        CHECK(steps < 20000);
        CHECK(fetched_audio);
        CHECK(fed < static_cast<int64_t>(bytes.size()) / 5 && fed < 2ll * 1024 * 1024);
        CHECK(ti.header_ready && ti.error == 0);
    }

    // Finding 3 (H4/M2): a hinted lookup through leading empty fragments near the box cap followed by
    // authoritative validation must count each fragment's nested boxes once.
    {
        AacFixture f = synthetic_fixture(48000, 2, 24);
        Mp4Options base;
        base.fragmented = true;
        base.with_sidx = true;
        base.sidx_skip_empty_fragments = true;
        base.use_elst = false;
        base.leading_empty_fragment = true;
        base.fragment_count = 2;
        auto b0 = build_mp4(f, base);
        int64_t boxes0 = 0;
        {
            ByteStore st0(static_cast<int64_t>(b0.size()));
            st0.write(0, b0.data(), b0.size());
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st0, n) == ReadResult::Ready);
            CHECK(idx.info().have_sidx);  // zero-duration empty fragment does not disable the hint path
            CHECK(idx.validate_all(st0, n) == ReadResult::Ready);
            boxes0 = mp4_test_box_count();
        }
        const int64_t free_n = 65535 - boxes0;
        CHECK(free_n > 0 && free_n < 65536);
        if (free_n > 0) {
            Mp4Options o = base;
            o.leading_free_boxes = static_cast<int>(free_n);
            std::vector<std::pair<int64_t, int64_t>> ranges;
            auto bytes = build_mp4(f, o, &ranges);
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            mp4_test_reset_counters();
            Mp4Index idx;
            Need n;
            CHECK(idx.parse(st, n) == ReadResult::Ready);
            CHECK(idx.info().have_sidx);
            AccessUnit au;
            ReadResult r = idx.locate_media_tick(st, 18LL * 1024, au, n);
            CHECK(r == ReadResult::Ready);
            if (r == ReadResult::Ready && ranges.size() > 18) {
                CHECK(au.offset == ranges[18].first);  // valid hinted lookup
            }
            r = idx.validate_all(st, n);
            if (r != ReadResult::Ready) {
                std::printf("  fix8 empty-prefix validate r=%d err=%s boxes=%lld free=%lld\n", (int)r,
                            idx.last_error().c_str(), (long long)mp4_test_box_count(), (long long)free_n);
            }
            CHECK(r == ReadResult::Ready);
            CHECK(mp4_test_box_count() <= 65535);
        }
    }

    // Shared WebM helpers for the playback/sparse/cue/BlockGroup findings.
    const std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                       0x80, 0xBB, 0, 0, 0, 0, 0};
    auto info_el = [&](uint64_t scale, float dur_units) {
        uint32_t u = 0;
        std::memcpy(&u, &dur_units, 4);
        std::vector<uint8_t> db = {static_cast<uint8_t>(u >> 24), static_cast<uint8_t>(u >> 16),
                                   static_cast<uint8_t>(u >> 8), static_cast<uint8_t>(u)};
        return el(eb::kInfo, cat({uint_el(eb::kTimecodeScale, scale, 4), el(eb::kDuration, db)}));
    };
    auto tracks_el = [&]() {
        auto track = el(eb::kTrackEntry,
                        cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                             el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(eb::kCodecPrivate, head),
                             uint_el(eb::kCodecDelay, 6500000, 4)}));
        return el(eb::kTracks, track);
    };
    auto block_el = [&](int16_t rel, const std::vector<uint8_t>& p) {
        std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
        b.insert(b.end(), p.begin(), p.end());
        return el(eb::kSimpleBlock, b);
    };
    auto cue_point = [&](uint64_t t_units, uint64_t pos) {
        return el(eb::kCuePoint,
                  cat({uint_el(eb::kCueTime, t_units, 2),
                       el(eb::kCueTrackPositions,
                          cat({uint_el(0xF7, 1, 1), uint_el(eb::kCueClusterPosition, pos, 4)}))}));
    };

    // Finding 4 (H10/M8): 10 ms Opus clusters with pre-skip 312 share a provisional -312 start. With an
    // indexed sparse stream and a 20 ms fetch limit, initial playback must still fetch the physical first cluster.
    {
        int e = 0;
        OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &e);
        CHECK(enc && e == OPUS_OK);
        std::vector<uint8_t> pkt10;
        if (enc) {
            std::vector<int16_t> pcm(480 * 2);
            for (int i = 0; i < 480; ++i) pcm[2 * i] = pcm[2 * i + 1] = static_cast<int16_t>(2000 * std::sin(0.04 * i));
            uint8_t buf[400];
            int n = opus_encode(enc, pcm.data(), 480, buf, sizeof(buf));
            CHECK(n > 0);
            if (n > 0) pkt10.assign(buf, buf + n);
            opus_encoder_destroy(enc);
        }
        CHECK(!pkt10.empty());
        if (!pkt10.empty()) {
            auto info = info_el(1000000, 60.0f);
            auto tracks = tracks_el();
            auto cp = [&](uint64_t t, uint64_t pos) { return cue_point(t, pos); };
            auto cues_for = [&](uint64_t pa, uint64_t pb) { return el(eb::kCues, cat({cp(0, pa), cp(10, pb)})); };
            auto ca = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt10)}));
            auto cb = el(eb::kCluster, cat({uint_el(eb::kTimecode, 10, 2), block_el(0, pkt10)}));
            auto cues0 = cues_for(0, 0);
            const uint64_t base = cues0.size() + info.size() + tracks.size();
            auto cues = cues_for(base, base + ca.size());
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tracks, ca, cb}))});
            const int64_t header_len = static_cast<int64_t>(bytes.size() - ca.size() - cb.size());
            const int64_t a_abs = header_len;
            auto sh = std::make_shared<Shared>();
            Track t(960, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), static_cast<size_t>(header_len)) == XC_OK);
            t.set_fetch_limit_ms(20);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.error == 0);
            bool done = false;
            int fetches = 0;
            bool fetched_first = false;
            for (int it = 0; it < 5000; ++it) {
                const bool worked = t.decode_some(0, 48000ll * 60, 32, nullptr);
                t.info(&ti);
                if (ti.error != 0) break;
                if (t.orig.first_missing(0, 648) == 648) {
                    done = true;
                    break;
                }
                int64_t from = 0, to = 0;
                if (t.next_fetch(64, &from, &to)) {
                    CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(bytes.size()));
                    if (from <= a_abs && to > a_abs) fetched_first = true;
                    CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                    ++fetches;
                    continue;
                }
                if (!worked) break;
            }
            if (!done) std::printf("  fix8 short-opus sparse failed fetches=%d err=%d first=%d miss=%lld\n",
                                   fetches, (int)ti.error, fetched_first ? 1 : 0,
                                   (long long)t.orig.first_missing(0, 648));
            CHECK(done && ti.header_ready && ti.error == 0);
            CHECK(fetched_first);
            CHECK(fetches > 1 && fetches < 500);
        }
    }

    // Finding 5 (H10/M8): contiguous unknown-size cluster A (0/20 ms packets) followed by B at 40 ms,
    // fetch limit 20 ms. Seed exactly through A: header is ready, decoding requires B's header beyond the
    // preload window, and next_fetch services only that bounded structural request.
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        std::vector<uint8_t> a_body = cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt), block_el(20, pkt)});
        std::vector<uint8_t> ua;
        put_id(ua, eb::kCluster);
        ua.push_back(0x01);
        for (int i = 0; i < 7; ++i) ua.push_back(0xFF);
        ua.insert(ua.end(), a_body.begin(), a_body.end());
        auto cb = el(eb::kCluster, cat({uint_el(eb::kTimecode, 40, 2), block_el(0, pkt)}));
        auto cues0 = el(eb::kCues, cat({cue_point(0, 0), cue_point(40, 0)}));
        const uint64_t base = cues0.size() + info.size() + tracks.size();
        auto cues = el(eb::kCues, cat({cue_point(0, base), cue_point(40, base + ua.size())}));
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tracks, ua, cb}))});
        const int64_t header_len = static_cast<int64_t>(bytes.size() - ua.size() - cb.size());
        const int64_t b_abs = header_len + static_cast<int64_t>(ua.size());
        auto sh = std::make_shared<Shared>();
        Track t(961, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), static_cast<size_t>(b_abs)) == XC_OK);  // exactly through A
        t.set_fetch_limit_ms(20);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        // A is unknown-size: its end requires B's header, which lies outside the 20 ms audio window.
        CHECK(!t.decode_some(0, 48000ll * 60, 32, nullptr));
        int64_t from = 0, to = 0;
        CHECK(t.next_fetch(64, &from, &to));
        CHECK(from == b_abs && to > b_abs && to - from <= 12);  // bounded structural header request only
        CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
        bool done = false;
        int fetches = 1;
        for (int it = 0; it < 500; ++it) {
            const bool worked = t.decode_some(0, 48000ll * 60, 32, nullptr);
            t.info(&ti);
            if (ti.error != 0) break;
            if (t.orig.first_missing(0, 648) == 648) {
                done = true;
                break;
            }
            if (t.next_fetch(64, &from, &to)) {
                CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(bytes.size()));
                CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                ++fetches;
                continue;
            }
            if (!worked) break;
        }
        if (!done) std::printf("  fix8 unknown-size discovery failed fetches=%d err=%d miss=%lld\n",
                               fetches, (int)ti.error, (long long)t.orig.first_missing(0, 648));
        CHECK(done && ti.header_ready && ti.error == 0);
        CHECK(fetches > 0 && fetches < 50);

        // Fully resident contiguous discovery fixture terminates through host_decode with exact end.
        auto sh2 = std::make_shared<Shared>();
        Track full(9610, sh2, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(full.feed(0, bytes.data(), bytes.size()) == XC_OK);
        const int64_t miss = full.host_decode(0, 48000ll * 60, 64);
        full.info(&ti);
        if (ti.error != 0 || miss != 2568) {
            std::printf("  fix8 contiguous host_decode miss=%lld err=%d dur=%lld\n", (long long)miss,
                        (int)ti.error, (long long)ti.duration_samples);
        }
        CHECK(miss == 2568 && ti.error == 0 && ti.duration_samples == 2568);
    }

    // Finding H3: a genuinely non-contiguous timeline (20 ms gap at 40 ms) is a terminal format error and
    // host_decode/host decode loops terminate with bounded progress instead of spinning on the hole.
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto ca = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt)}));
        auto cb = el(eb::kCluster, cat({uint_el(eb::kTimecode, 40, 2), block_el(0, pkt)}));
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, ca, cb}))});
        auto sh = std::make_shared<Shared>();
        Track t(9611, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        int calls = 0;
        for (; calls < 32; ++calls) {
            const bool worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
            t.info(&ti);
            if (ti.error != 0) break;
            if (!worked) break;
        }
        CHECK(calls < 32);
        CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
        auto sh2 = std::make_shared<Shared>();
        Track h(9612, sh2, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(h.feed(0, bytes.data(), bytes.size()) == XC_OK);
        const int64_t miss = h.host_decode(0, 48000ll * 60, 64);
        h.info(&ti);
        CHECK(miss >= 0);
        CHECK(ti.error == XC_ERR_FORMAT && h.has_error());
    }

    // Finding H3a: host_decode must continue through legitimate sequential catch-up and cold-seek pre-roll
    // even when the first decode_some() call makes cursor progress before filling [from, to).
    {
        auto build_20ms = [&](int packets) {
            auto info = info_el(1000000, static_cast<float>(packets * 20));
            auto tracks = tracks_el();
            const std::vector<uint8_t> pkt = {0xF8, 0, 0};
            std::vector<uint8_t> body = uint_el(eb::kTimecode, 0, 2);
            for (int i = 0; i < packets; ++i) {
                auto bl = block_el(static_cast<int16_t>(i * 20), pkt);
                body.insert(body.end(), bl.begin(), bl.end());
            }
            auto cl = el(eb::kCluster, body);
            return cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cl}))});
        };
        {
            auto bytes = build_20ms(150);  // 3 s of 20 ms packets, fully resident
            auto sh = std::make_shared<Shared>();
            Track t(9616, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.header_ready && ti.error == 0);
            CHECK(t.host_decode(0, 960, 64) == 960);
            const int64_t miss = t.host_decode(80000, 96000, 64);
            t.info(&ti);
            if (miss != 96000 || ti.error != 0) {
                std::printf("  fix9 H3a sequential host_decode miss=%lld err=%d\n", (long long)miss,
                            (int)ti.error);
            }
            CHECK(miss == 96000);
            CHECK(ti.error == 0);
        }
        {
            auto bytes = build_20ms(100);  // 2 s of 20 ms packets, cold seek with max_packets=4 pre-roll
            auto sh = std::make_shared<Shared>();
            Track t(9617, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            const int64_t expected_end = 100 * 960 - 312;
            const int64_t miss = t.host_decode(48000, 96000, 4);
            t.info(&ti);
            if (miss != expected_end || ti.error != 0) {
                std::printf("  fix9 H3a pre-roll host_decode miss=%lld want=%lld err=%d\n", (long long)miss,
                            (long long)expected_end, (int)ti.error);
            }
            CHECK(miss == expected_end);
            CHECK(ti.error == 0);
            CHECK(ti.duration_samples == expected_end);
            CHECK(t.orig.first_missing(48000, expected_end) == expected_end);
        }
    }

    // Finding H3b: split-budget laced DiscardPadding (max_packets=2 and 25) and a mid-stream
    // DiscardPadding hole must terminate instead of reset/re-decode looping.
    {
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto laced_fixed_padded = [&](int count, uint64_t pad_ns) {
            std::vector<uint8_t> blk = {0x81, 0, 0, static_cast<uint8_t>(0x80 | (2 << 1))};
            blk.push_back(static_cast<uint8_t>(count - 1));
            for (int i = 0; i < count; ++i) blk.insert(blk.end(), pkt.begin(), pkt.end());
            auto bg = el(eb::kBlockGroup,
                         cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, pad_ns, 8)}));
            auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), bg}));
            return cat({el(eb::kEBML, {}),
                        el(eb::kSegment, cat({info_el(1000000, static_cast<float>(count * 20 + 60)),
                                              tracks_el(), cl}))});
        };
        auto decode_budget_ok = [&](const std::vector<uint8_t>& bytes, int64_t expected, int max_packets) {
            auto sh = std::make_shared<Shared>();
            Track t(9618, sh, static_cast<int64_t>(bytes.size()), 0, false);
            if (t.feed(0, bytes.data(), bytes.size()) != XC_OK) return false;
            xc_track_info ti{};
            bool done = false;
            for (int i = 0; i < 400; ++i) {
                const bool worked = t.decode_some(0, 48000ll * 60, max_packets, nullptr);
                t.info(&ti);
                if (ti.error != 0) break;
                if (ti.duration_samples == expected && t.orig.ready_run(0, expected) == expected &&
                    t.orig.first_missing(0, expected) == expected) {
                    done = true;
                    break;
                }
                if (!worked) break;
            }
            t.info(&ti);
            return done && ti.error == 0 && ti.duration_samples == expected;
        };
        CHECK(decode_budget_ok(laced_fixed_padded(3, 30000000ull), 3 * 960 - 312 - 1440, 2));
        CHECK(decode_budget_ok(laced_fixed_padded(30, 550000000ull), 30 * 960 - 312 - 26400, 25));
        {
            std::vector<uint8_t> blk = {0x81, 0, 0, 0x80};
            blk.insert(blk.end(), pkt.begin(), pkt.end());
            auto bg = el(eb::kBlockGroup,
                         cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, 10000000ull, 8)}));
            auto cl = el(eb::kCluster,
                         cat({uint_el(eb::kTimecode, 0, 2), bg, block_el(20, pkt)}));
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info_el(1000000, 60.0f),
                                                                     tracks_el(), cl}))});
            auto sh = std::make_shared<Shared>();
            Track t(9619, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            int calls = 0;
            for (; calls < 32; ++calls) {
                const bool worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
                t.info(&ti);
                if (ti.error != 0) break;
                if (!worked) break;
            }
            if (calls >= 32 || ti.error != XC_ERR_FORMAT) {
                std::printf("  fix9 H3b mid-stream pad calls=%d err=%d miss=%lld\n", calls, (int)ti.error,
                            (long long)t.orig.first_missing(0, 168));
            }
            CHECK(calls < 32);
            CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
            CHECK(t.orig.first_missing(0, 168) == 168);
            const int64_t hmiss = t.host_decode(0, 48000ll * 60, 64);
            CHECK(hmiss >= 0);
            CHECK(t.has_error());
        }
    }

    // High 1 / High 3: gaps inside [from, to) must still terminate with XC_ERR_FORMAT even when the next
    // packet starts at or after `to`, including leading gaps and mid-stream DiscardPadding holes.
    {
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        auto ca = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt)}));
        auto cb = el(eb::kCluster, cat({uint_el(eb::kTimecode, 40, 2), block_el(0, pkt)}));
        // Exact H3 gap fixture under to=960: cb at 1608 >= to is still an unfillable gap in [0, 960).
        {
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, ca, cb}))});
            auto sh = std::make_shared<Shared>();
            Track t(9700, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.header_ready && ti.error == 0);
            const bool worked = t.decode_some(0, 960, 64, nullptr);
            t.info(&ti);
            if (worked || ti.error != XC_ERR_FORMAT || t.orig.first_missing(0, 960) != 648) {
                std::printf("  fix11 H3 to=960 worked=%d err=%d miss=%lld\n", worked ? 1 : 0, (int)ti.error,
                            (long long)t.orig.first_missing(0, 960));
            }
            CHECK(!worked);
            CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
            CHECK(t.orig.first_missing(0, 960) == 648);
            CHECK(t.orig.ready_run(0, 960) == 0);
            auto sh2 = std::make_shared<Shared>();
            Track h(9701, sh2, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(h.feed(0, bytes.data(), bytes.size()) == XC_OK);
            const int64_t miss = h.host_decode(0, 960, 64);
            h.info(&ti);
            CHECK(miss == 648);
            CHECK(ti.error == XC_ERR_FORMAT && h.has_error());
        }
        // Leading gap at/after to: first cluster at 40 ms under to=960 errors instead of stalling with err=0.
        {
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cb}))});
            auto sh = std::make_shared<Shared>();
            Track t(9702, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            int calls = 0;
            for (; calls < 8; ++calls) {
                const bool worked = t.decode_some(0, 960, 64, nullptr);
                t.info(&ti);
                if (ti.error != 0 || !worked) break;
            }
            CHECK(calls < 8);
            CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
            CHECK(t.orig.first_missing(0, 960) == 0);
        }
        // Mid-stream DiscardPadding hole followed by a packet at/after to still raises XC_ERR_FORMAT.
        {
            std::vector<uint8_t> blk = {0x81, 0, 0, 0x80};
            blk.insert(blk.end(), pkt.begin(), pkt.end());
            auto bg = el(eb::kBlockGroup,
                         cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, 10000000ull, 8)}));
            auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), bg, block_el(20, pkt)}));
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cl}))});
            auto sh = std::make_shared<Shared>();
            Track t(9703, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            int calls = 0;
            for (; calls < 8; ++calls) {
                const bool worked = t.decode_some(0, 500, 64, nullptr);
                t.info(&ti);
                if (ti.error != 0 || !worked) break;
            }
            if (calls >= 8 || ti.error != XC_ERR_FORMAT || t.orig.first_missing(0, 500) != 168) {
                std::printf("  fix11 mid-stream trim gap calls=%d err=%d miss=%lld\n", calls, (int)ti.error,
                            (long long)t.orig.first_missing(0, 500));
            }
            CHECK(calls < 8);
            CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
            CHECK(t.orig.first_missing(0, 500) == 168);
        }
    }

    // High 2 / Medium 1: seeking across an empty (video-only) intermediate cluster must step back to the
    // previous audio cluster instead of skipping forward into a later cluster.
    {
        auto info = info_el(1000000, 6000.0f);
        auto audio_track = el(eb::kTrackEntry,
                              cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                                   el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(eb::kCodecPrivate, head),
                                   uint_el(eb::kCodecDelay, 6500000, 4)}));
        auto video_track = el(eb::kTrackEntry,
                              cat({uint_el(eb::kTrackNumber, 2, 1), uint_el(eb::kTrackType, 1, 1),
                                   el(eb::kCodecID, {'V', '_', 'V', 'P', '9'})}));
        auto tracks = el(eb::kTracks, cat({audio_track, video_track}));
        auto video_block_el = [&](int16_t rel, const std::vector<uint8_t>& p) {
            std::vector<uint8_t> b = {0x82, static_cast<uint8_t>(rel >> 8),
                                      static_cast<uint8_t>(rel & 0xFF), 0x80};
            b.insert(b.end(), p.begin(), p.end());
            return el(eb::kSimpleBlock, b);
        };
        const std::vector<uint8_t> dtx = {0xF8, 0, 0};
        std::vector<uint8_t> c0_body = uint_el(eb::kTimecode, 0, 2);
        for (int i = 0; i < 250; ++i) {
            auto bl = block_el(static_cast<int16_t>(i * 20), dtx);
            c0_body.insert(c0_body.end(), bl.begin(), bl.end());
        }
        auto c0 = el(eb::kCluster, c0_body);
        auto c1 = el(eb::kCluster, cat({uint_el(eb::kTimecode, 4000, 2), video_block_el(0, {0x00})}));
        std::vector<uint8_t> c2_body = uint_el(eb::kTimecode, 5000, 2);
        for (int i = 0; i < 10; ++i) {
            auto bl = block_el(static_cast<int16_t>(i * 20), dtx);
            c2_body.insert(c2_body.end(), bl.begin(), bl.end());
        }
        auto c2 = el(eb::kCluster, c2_body);
        auto mk_cues = [&](uint64_t pa, uint64_t pb, uint64_t pc) {
            return el(eb::kCues, cat({cue_point(0, pa), cue_point(4000, pb), cue_point(5000, pc)}));
        };
        auto cues0 = mk_cues(0, 0, 0);
        const uint64_t base = cues0.size() + info.size() + tracks.size();
        auto cues = mk_cues(base, base + c0.size(), base + c0.size() + c1.size());
        CHECK(cues.size() == cues0.size());
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tracks, c0, c1, c2}))});
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        WebmHeader wh;
        int64_t nf = 0, nt = 0;
        std::string err;
        CHECK(parse_header(st, &wh, &nf, &nt, &err) == ParseResult::Done);
        CHECK(wh.clusters.size() == 3);
        auto sh = std::make_shared<Shared>();
        Track t(9704, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        const int64_t miss = t.host_decode(216000, 216960, 64);
        t.info(&ti);
        if (ti.error != 0 || miss != 216960 || t.orig.ready_run(216000, 960) != 960) {
            std::printf("  fix11 video-only seek miss=%lld err=%d run=%lld\n", (long long)miss, (int)ti.error,
                        (long long)t.orig.ready_run(216000, 960));
        }
        CHECK(miss == 216960);
        CHECK(ti.error == 0 && !t.has_error());
        CHECK(t.orig.ready_run(216000, 960) == 960);
        CHECK(t.orig.first_missing(216000, 216960) == 216960);
    }

    // High 2 regression: a cold seek into a sparse WebM gap follows the contiguous-timeline contract and
    // raises XC_ERR_FORMAT consistently instead of silently skipping the hole.
    {
        auto info = info_el(1000000, 2000.0f);
        auto tracks = tracks_el();
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto ca = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt)}));
        auto cb = el(eb::kCluster, cat({uint_el(eb::kTimecode, 1000, 2), block_el(0, pkt)}));
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, ca, cb}))});
        auto sh = std::make_shared<Shared>();
        Track t(9705, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        xc_track_info ti{};
        int calls = 0;
        for (; calls < 8; ++calls) {
            const bool worked = t.decode_some(40000, 48000, 64, nullptr);
            t.info(&ti);
            if (ti.error != 0 || !worked) break;
        }
        CHECK(calls < 8);
        CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
    }

    // Medium 1: valid <=48-sample jitter across `to` snaps onto the continuation and must not re-decode the
    // boundary packet (mutating opus decoder state) on the following call.
    {
        int e = 0;
        OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &e);
        CHECK(enc && e == OPUS_OK);
        std::vector<std::vector<uint8_t>> pks;
        if (enc) {
            for (int i = 0; i < 2; ++i) {
                std::vector<int16_t> pcm(960 * 2);
                for (int sm = 0; sm < 960; ++sm) {
                    const double tt = (i * 960 + sm) / 48000.0;
                    const int16_t v = static_cast<int16_t>(
                        5000 * std::sin(2 * 3.14159265 * (300.0 + 400.0 * i) * tt));
                    pcm[2 * sm] = pcm[2 * sm + 1] = v;
                }
                uint8_t buf[600];
                const int n = opus_encode(enc, pcm.data(), 960, buf, sizeof(buf));
                CHECK(n > 0);
                if (n > 0) pks.emplace_back(buf, buf + n);
            }
            opus_encoder_destroy(enc);
        }
        CHECK(pks.size() == 2);
        if (pks.size() == 2) {
            std::vector<uint8_t> head936 = head;
            head936[10] = static_cast<uint8_t>(936 & 0xFF);
            head936[11] = static_cast<uint8_t>((936 >> 8) & 0xFF);
            auto info = info_el(1000000, 60.0f);
            auto tracks = el(eb::kTracks,
                             el(eb::kTrackEntry,
                                cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                                     el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}),
                                     el(eb::kCodecPrivate, head936), uint_el(eb::kCodecDelay, 19500000, 4)})));
            auto ca = el(eb::kCluster, cat({uint_el(eb::kTimecode, 7, 2), block_el(0, pks[0])}));
            auto cb = el(eb::kCluster, cat({uint_el(eb::kTimecode, 27, 2), block_el(0, pks[1])}));
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, ca, cb}))});
            auto sh = std::make_shared<Shared>();
            Track t(9706, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            const bool worked = t.decode_some(0, 984, 64, nullptr);
            t.info(&ti);
            if (!worked || ti.error != 0 || t.orig.first_missing(0, 984) != 984) {
                std::printf("  fix11 jitter to=984 worked=%d err=%d miss=%lld\n", worked ? 1 : 0, (int)ti.error,
                            (long long)t.orig.first_missing(0, 984));
            }
            CHECK(worked);
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(t.orig.ready_run(0, 984) == 984);
            CHECK(t.orig.first_missing(0, 984) == 984);
            // Second call over the snapped continuation must be a no-op, not a duplicate opus_decode(pk1).
            t.decode_some(984, 1920, 64, nullptr);
            t.info(&ti);
            CHECK(ti.error == 0);
            std::vector<int16_t> got(1920 * 2, 0);
            t.orig.read(0, 1920, got.data());
            auto sh2 = std::make_shared<Shared>();
            Track clean(9707, sh2, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(clean.feed(0, bytes.data(), bytes.size()) == XC_OK);
            CHECK(clean.decode_some(0, 1920, 64, nullptr));
            clean.info(&ti);
            CHECK(ti.error == 0 && ti.duration_samples == 1920);
            std::vector<int16_t> want(1920 * 2, 0);
            clean.orig.read(0, 1920, want.data());
            CHECK(got == want);
        }
    }

    // High 3b: mid-stream DiscardPadding must terminate on max_packets and cluster boundaries, including
    // cross-cluster and 1..48-sample trim cases; trailing full trims must drain within the packet budget.
    {
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        auto padded_single = [&](uint64_t pad_ns) {
            std::vector<uint8_t> blk = {0x81, 0, 0, 0x80};
            blk.insert(blk.end(), pkt.begin(), pkt.end());
            return el(eb::kBlockGroup,
                      cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, pad_ns, 8)}));
        };
        auto expect_format_error = [&](const std::vector<uint8_t>& bytes, int max_packets,
                                       const char* label) -> bool {
            auto sh = std::make_shared<Shared>();
            Track t(9708, sh, static_cast<int64_t>(bytes.size()), 0, false);
            if (t.feed(0, bytes.data(), bytes.size()) != XC_OK) return false;
            xc_track_info ti{};
            int calls = 0;
            for (; calls < 64;) {
                ++calls;
                const bool worked = t.decode_some(0, 48000ll * 60, max_packets, nullptr);
                t.info(&ti);
                if (ti.error != 0 || !worked) break;
            }
            const bool ok = calls < 64 && ti.error == XC_ERR_FORMAT && t.has_error();
            if (!ok) {
                std::printf("  fix11 %s max_packets=%d calls=%d err=%d\n", label, max_packets, calls,
                            (int)ti.error);
            }
            return ok;
        };
        // Mid-stream 10 ms pad at max_packets=1 and 3.
        {
            auto cl = el(eb::kCluster,
                         cat({uint_el(eb::kTimecode, 0, 2), padded_single(10000000ull), block_el(20, pkt)}));
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cl}))});
            CHECK(expect_format_error(bytes, 1, "midstream pad"));
            CHECK(expect_format_error(bytes, 3, "midstream pad"));
        }
        // 3 x 20 ms laced BlockGroup (30 ms pad) + following SimpleBlock(60 ms) at max_packets=3.
        {
            std::vector<uint8_t> blk = {0x81, 0, 0, static_cast<uint8_t>(0x80 | (2 << 1))};
            blk.push_back(2);  // 3 frames
            for (int i = 0; i < 3; ++i) blk.insert(blk.end(), pkt.begin(), pkt.end());
            auto bg = el(eb::kBlockGroup,
                         cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, 30000000ull, 8)}));
            auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), bg, block_el(60, pkt)}));
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cl}))});
            CHECK(expect_format_error(bytes, 3, "laced midstream pad"));
            CHECK(expect_format_error(bytes, 2, "laced midstream pad"));
        }
        // Cross-cluster mid-stream DiscardPadding with the following cluster both parsed (Cues) and unparsed.
        for (int with_cues = 0; with_cues < 2; ++with_cues) {
            auto c0 = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), padded_single(10000000ull)}));
            auto c1 = el(eb::kCluster, cat({uint_el(eb::kTimecode, 20, 2), block_el(0, pkt)}));
            std::vector<uint8_t> bytes;
            if (with_cues) {
                auto mk_cues = [&](uint64_t pa, uint64_t pb) {
                    return el(eb::kCues, cat({cue_point(0, pa), cue_point(20, pb)}));
                };
                auto cues0 = mk_cues(0, 0);
                const uint64_t base = cues0.size() + info.size() + tracks.size();
                auto cues = mk_cues(base, base + c0.size());
                CHECK(cues.size() == cues0.size());
                bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tracks, c0, c1}))});
            } else {
                bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, c0, c1}))});
            }
            CHECK(expect_format_error(bytes, 1, with_cues ? "cross-cluster pad cues" : "cross-cluster pad"));
        }
        // 500,000 ns = 24 samples mid-stream DiscardPadding snaps onto the trim frontier (no unfillable hole).
        {
            auto cl = el(eb::kCluster,
                         cat({uint_el(eb::kTimecode, 0, 2), padded_single(500000ull), block_el(20, pkt)}));
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cl}))});
            auto sh = std::make_shared<Shared>();
            Track t(9709, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            bool done = false;
            int calls = 0;
            for (; calls < 64;) {
                ++calls;
                const bool worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
                t.info(&ti);
                if (ti.error != 0) break;
                if (ti.duration_samples == 1584 && t.orig.ready_run(0, 1584) == 1584 &&
                    t.orig.first_missing(0, 1584) == 1584) {
                    done = true;
                    break;
                }
                if (!worked) break;
            }
            if (!done || ti.error != 0 || ti.duration_samples != 1584) {
                std::printf("  fix11 24-sample pad calls=%d done=%d err=%d dur=%lld miss=%lld\n", calls,
                            done ? 1 : 0, (int)ti.error, (long long)ti.duration_samples,
                            (long long)t.orig.first_missing(0, 1584));
            }
            CHECK(done && calls < 64);
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == 1584);
            CHECK(t.orig.ready_run(0, 1584) == 1584);
            CHECK(t.orig.first_missing(0, 1584) == 1584);
        }
        // Medium 1: trailing fully-trimmed packets drain within max_packets=25 even with tight Info.Duration.
        {
            std::vector<uint8_t> blk = {0x81, 0, 0, static_cast<uint8_t>(0x80 | (2 << 1))};
            blk.push_back(29);  // 30 frames
            for (int i = 0; i < 30; ++i) blk.insert(blk.end(), pkt.begin(), pkt.end());
            auto bg = el(eb::kBlockGroup,
                         cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, 550000000ull, 8)}));
            auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), bg}));
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cl}))});
            auto sh = std::make_shared<Shared>();
            Track t(9710, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            xc_track_info ti{};
            bool done = false;
            int calls = 0;
            for (; calls < 64;) {
                ++calls;
                const bool worked = t.decode_some(0, 48000ll * 60, 25, nullptr);
                t.info(&ti);
                if (ti.error != 0) break;
                if (ti.duration_samples == 2088 && t.orig.ready_run(0, 2088) == 2088 &&
                    t.orig.first_missing(0, 2088) == 2088) {
                    done = true;
                    break;
                }
                if (!worked) break;
            }
            if (!done || ti.error != 0 || calls > 4 || ti.duration_samples != 2088) {
                std::printf("  fix11 tight-duration drain calls=%d done=%d err=%d dur=%lld\n", calls,
                            done ? 1 : 0, (int)ti.error, (long long)ti.duration_samples);
            }
            CHECK(done && calls <= 4);
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == 2088);
            CHECK(t.orig.ready_run(0, 2088) == 2088);
            CHECK(t.orig.first_missing(0, 2088) == 2088);
        }
    }

    // Finding H1: with 1,000 indexed 40 ms clusters and a 20 ms preload limit, fetching until idle must
    // stay within the in-window audio and never chase deferred cue validation across the file.
    {
        int e = 0;
        OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &e);
        CHECK(enc && e == OPUS_OK);
        std::vector<uint8_t> pkt20;
        if (enc) {
            std::vector<int16_t> pcm(960 * 2);
            for (int i = 0; i < 960; ++i) {
                pcm[2 * i] = pcm[2 * i + 1] = static_cast<int16_t>(1500 * std::sin(0.03 * i));
            }
            uint8_t buf[400];
            const int n = opus_encode(enc, pcm.data(), 960, buf, sizeof(buf));
            CHECK(n > 0);
            if (n > 0) pkt20.assign(buf, buf + n);
            opus_encoder_destroy(enc);
        }
        CHECK(!pkt20.empty());
        if (!pkt20.empty()) {
            const size_t nclusters = 1000;
            auto info = info_el(1000000, 40000.0f);
            auto tracks = tracks_el();
            auto mk_cluster = [&](size_t i) {
                return el(eb::kCluster,
                          cat({uint_el(eb::kTimecode, static_cast<uint64_t>(i) * 40, 2), block_el(0, pkt20),
                               block_el(20, pkt20)}));
            };
            auto cl0 = mk_cluster(0);
            auto mk_cues = [&](uint64_t base_pos, size_t cluster_size) {
                std::vector<uint8_t> body;
                body.reserve(nclusters * 32);
                for (size_t i = 0; i < nclusters; ++i) {
                    body = cat({body, cue_point(static_cast<uint64_t>(i) * 40,
                                                base_pos + i * cluster_size)});
                }
                return el(eb::kCues, body);
            };
            auto cues0 = mk_cues(0, cl0.size());
            const uint64_t base = cues0.size() + info.size() + tracks.size();
            auto cues = mk_cues(base, cl0.size());
            CHECK(cues.size() == cues0.size());
            std::vector<uint8_t> clusters;
            clusters.reserve(nclusters * cl0.size());
            for (size_t i = 0; i < nclusters; ++i) {
                auto cl = mk_cluster(i);
                clusters.insert(clusters.end(), cl.begin(), cl.end());
            }
            auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tracks, clusters}))});
            const int64_t header_len = static_cast<int64_t>(bytes.size() - clusters.size());
            auto sh = std::make_shared<Shared>();
            Track t(9613, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), static_cast<size_t>(header_len)) == XC_OK);
            t.set_fetch_limit_ms(20);
            xc_track_info ti{};
            int64_t fetched = 0;
            int fetches = 0;
            bool decoded_first = false;
            int iters = 0;
            for (; iters < 20000; ++iters) {
                const bool worked = t.decode_some(0, 48000ll * 60, 32, nullptr);
                t.info(&ti);
                if (ti.error != 0) break;
                if (t.orig.first_missing(0, 648) == 648) decoded_first = true;
                int64_t from = 0, to = 0;
                if (t.next_fetch(64, &from, &to)) {
                    CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(bytes.size()));
                    fetched += to - from;
                    CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                    ++fetches;
                    continue;
                }
                if (!worked) break;
            }
            if (!decoded_first || ti.error != 0 || fetched != static_cast<int64_t>(cl0.size()) ||
                fetches >= 50) {
                std::printf("  fix8 H1 bounded fetch iters=%d fetches=%d fetched=%lld c0=%zu file=%zu err=%d first=%d\n",
                            iters, fetches, (long long)fetched, cl0.size(), bytes.size(), (int)ti.error,
                            decoded_first ? 1 : 0);
            }
            CHECK(iters < 20000);
            CHECK(ti.header_ready && ti.error == 0);
            CHECK(decoded_first);
            CHECK(fetches > 0 && fetches < 50);
            CHECK(fetched == static_cast<int64_t>(cl0.size()));  // zero out-of-window bytes for sized clusters
        }

        // H1 fix9: 1,000 indexed clusters where decode_some() advances to out-of-window c[1]. Structural
        // scanning of c[1] must never fetch bytes beyond the in-window c[0] (+ its 12-byte terminating
        // next-cluster header for unknown-size clusters).
        auto run_bounded_case = [&](const std::vector<uint8_t>& bytes, size_t cl0_size,
                                    const char* label) -> std::pair<int64_t, xc_track_info> {
            const int64_t header_len = static_cast<int64_t>(bytes.size()) -
                                       static_cast<int64_t>(cl0_size) * 1000;
            auto sh = std::make_shared<Shared>();
            Track t(9620, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), static_cast<size_t>(header_len)) == XC_OK);
            t.set_fetch_limit_ms(20);
            xc_track_info ti{};
            int64_t fetched = 0;
            int fetches = 0;
            bool decoded_first = false;
            int iters = 0;
            for (; iters < 20000; ++iters) {
                const bool worked = t.decode_some(0, 48000ll * 60, 32, nullptr);
                t.info(&ti);
                if (ti.error != 0) break;
                if (t.orig.first_missing(0, 648) == 648) decoded_first = true;
                int64_t from = 0, to = 0;
                if (t.next_fetch(64, &from, &to)) {
                    CHECK(from >= 0 && to > from && to <= static_cast<int64_t>(bytes.size()));
                    fetched += to - from;
                    CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                    ++fetches;
                    continue;
                }
                if (!worked) break;
            }
            if (iters >= 20000 || ti.error != 0 || !decoded_first) {
                std::printf("  fix9 H1 %s failed iters=%d fetches=%d fetched=%lld c0=%zu err=%d first=%d\n",
                            label, iters, fetches, (long long)fetched, cl0_size, (int)ti.error,
                            decoded_first ? 1 : 0);
            }
            CHECK(iters < 20000);
            CHECK(ti.header_ready && ti.error == 0);
            CHECK(decoded_first);
            CHECK(fetches > 0);
            return {fetched, ti};
        };
        auto build_indexed = [&](auto&& mk_cluster) {
            auto info = info_el(1000000, 40000.0f);
            auto tracks = tracks_el();
            auto cl0 = mk_cluster(0);
            auto mk_cues = [&](uint64_t base_pos, size_t cluster_size) {
                std::vector<uint8_t> body;
                body.reserve(1000 * 32);
                for (size_t i = 0; i < 1000; ++i) {
                    auto cp = cue_point(static_cast<uint64_t>(i) * 40, base_pos + i * cluster_size);
                    body.insert(body.end(), cp.begin(), cp.end());
                }
                return el(eb::kCues, body);
            };
            auto cues0 = mk_cues(0, cl0.size());
            const uint64_t base = cues0.size() + info.size() + tracks.size();
            auto cues = mk_cues(base, cl0.size());
            CHECK(cues.size() == cues0.size());
            std::vector<uint8_t> clusters;
            clusters.reserve(1000 * cl0.size());
            for (size_t i = 0; i < 1000; ++i) {
                auto cl = mk_cluster(i);
                clusters.insert(clusters.end(), cl.begin(), cl.end());
            }
            return cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tracks, clusters}))});
        };
        {
            // Unknown-size DTX clusters (Timecode first, 2 x {0xF8,0,0}).
            const std::vector<uint8_t> dtx = {0xF8, 0, 0};
            auto mk_unknown_dtx = [&](size_t i) {
                std::vector<uint8_t> c;
                put_id(c, eb::kCluster);
                c.push_back(0xFF);  // 1-byte unknown size
                auto body = cat({uint_el(eb::kTimecode, static_cast<uint64_t>(i) * 40, 2),
                                 block_el(0, dtx), block_el(20, dtx)});
                c.insert(c.end(), body.begin(), body.end());
                return c;
            };
            auto bytes = build_indexed(mk_unknown_dtx);
            const size_t cl0_size = mk_unknown_dtx(0).size();
            auto r = run_bounded_case(bytes, cl0_size, "unknown-size DTX");
            if (r.first > static_cast<int64_t>(cl0_size) + 12) {
                std::printf("  fix9 H1 unknown-size DTX fetched=%lld c0=%zu\n", (long long)r.first, cl0_size);
            }
            CHECK(r.first <= static_cast<int64_t>(cl0_size) + 12);
        }
        {
            // Sized DTX clusters with Timecode after the blocks.
            const std::vector<uint8_t> dtx = {0xF8, 0, 0};
            auto mk_sized_dtx_tail_tc = [&](size_t i) {
                return el(eb::kCluster,
                          cat({block_el(0, dtx), block_el(20, dtx),
                               uint_el(eb::kTimecode, static_cast<uint64_t>(i) * 40, 2)}));
            };
            auto bytes = build_indexed(mk_sized_dtx_tail_tc);
            const size_t cl0_size = mk_sized_dtx_tail_tc(0).size();
            auto r = run_bounded_case(bytes, cl0_size, "sized DTX tail Timecode");
            if (r.first != static_cast<int64_t>(cl0_size)) {
                std::printf("  fix9 H1 sized DTX fetched=%lld c0=%zu\n", (long long)r.first, cl0_size);
            }
            CHECK(r.first == static_cast<int64_t>(cl0_size));
        }
        {
            // Unknown-size 16 x 2.5 ms clusters (TOC 0x80).
            const std::vector<uint8_t> pkt25 = {0x80, 0, 0};
            auto mk_unknown_16x25 = [&](size_t i) {
                std::vector<uint8_t> body = uint_el(eb::kTimecode, static_cast<uint64_t>(i) * 40, 2);
                for (int j = 0; j < 16; ++j) {
                    auto bl = block_el(static_cast<int16_t>((j * 5) / 2), pkt25);
                    body.insert(body.end(), bl.begin(), bl.end());
                }
                std::vector<uint8_t> c;
                put_id(c, eb::kCluster);
                c.push_back(0xFF);
                c.insert(c.end(), body.begin(), body.end());
                return c;
            };
            auto bytes = build_indexed(mk_unknown_16x25);
            const size_t cl0_size = mk_unknown_16x25(0).size();
            auto r = run_bounded_case(bytes, cl0_size, "unknown-size 16x2.5ms");
            if (r.first > static_cast<int64_t>(cl0_size) + 12) {
                std::printf("  fix9 H1 16x2.5ms fetched=%lld c0=%zu\n", (long long)r.first, cl0_size);
            }
            CHECK(r.first <= static_cast<int64_t>(cl0_size) + 12);
        }
    }

    // Finding H2: 10 ms clusters share the provisional -312 start, B begins on a ByteStore page boundary
    // and the declared stream exceeds 48 MiB. Eviction must keep the physical-first partial active cluster
    // instead of discarding it every cycle; offload cluster_at(0) must also select A.
    {
        int e = 0;
        OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &e);
        CHECK(enc && e == OPUS_OK);
        std::vector<uint8_t> pkt10;
        if (enc) {
            std::vector<int16_t> pcm(480 * 2);
            for (int i = 0; i < 480; ++i) {
                pcm[2 * i] = pcm[2 * i + 1] = static_cast<int16_t>(1800 * std::sin(0.05 * i));
            }
            uint8_t buf[400];
            const int n = opus_encode(enc, pcm.data(), 480, buf, sizeof(buf));
            CHECK(n > 0);
            if (n > 0) pkt10.assign(buf, buf + n);
            opus_encoder_destroy(enc);
        }
        CHECK(!pkt10.empty());
        if (!pkt10.empty()) {
            auto info = info_el(1000000, 1000.0f);
            auto tracks = tracks_el();
            auto ca = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt10)}));
            auto cb = el(eb::kCluster, cat({uint_el(eb::kTimecode, 10, 2), block_el(0, pkt10)}));
            auto cues0 = el(eb::kCues, cat({cue_point(0, 0), cue_point(10, 0)}));
            auto make_file = [&](size_t pad_body) {
                auto pad = el(eb::kVoid, std::vector<uint8_t>(pad_body, 0));
                const uint64_t base = cues0.size() + info.size() + tracks.size() + pad.size();
                auto cues = el(eb::kCues, cat({cue_point(0, base), cue_point(10, base + ca.size())}));
                auto seg = el(eb::kSegment, cat({cues, info, tracks, pad, ca, cb}));
                return cat({el(eb::kEBML, {}), seg});
            };
            auto prelim = make_file(0);
            const int64_t b_off0 = static_cast<int64_t>(prelim.size() - cb.size());
            const int64_t need_pad = 2 * ByteStore::kPage - b_off0;
            CHECK(need_pad > 0);
            size_t pad_body = need_pad > 0 ? static_cast<size_t>(need_pad) : 0;  // fixed el() Void header cancels
            auto bytes = make_file(pad_body);
            const int64_t header_len = static_cast<int64_t>(bytes.size() - ca.size() - cb.size());
            const int64_t a_abs = header_len;
            const int64_t b_abs = header_len + static_cast<int64_t>(ca.size());
            CHECK(b_abs == 2 * ByteStore::kPage);  // B begins exactly on a page boundary
            const int64_t declared_len = 49ll * 1024 * 1024;
            for (int snapmode : {0, 1}) {
                auto sh = std::make_shared<Shared>();
                Track t(9614, sh, declared_len, 0, false);
                CHECK(t.feed(0, bytes.data(), static_cast<size_t>(a_abs)) == XC_OK);
                int64_t off = -1, cs = 0, ce = 0;
                // parse_header needs the first cluster header bytes; push one header fetch first.
                int64_t from = 0, to = 0;
                CHECK(t.next_fetch(64, &from, &to));
                CHECK(from == a_abs && to > from && to <= static_cast<int64_t>(bytes.size()));
                CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                xc_track_info ti{};
                t.info(&ti);
                CHECK(ti.header_ready && ti.error == 0);
                CHECK(t.cluster_at(0, &off, &cs, &ce) == XC_OK && off == a_abs);
                t.set_role_position_and_bump(kRoleCurrent, 0);
                DecodeSnapshot snap = t.op_snapshot();
                snap.from = 0;
                snap.to = 4800;
                bool progressed = false;
                int cycles = 0;
                int same_range = 0;
                int64_t last_from = -1, last_to = -1;
                for (; cycles < 200; ++cycles) {
                    const bool worked = snapmode ? t.decode_some_snapshot(snap, 32, nullptr)
                                                 : t.decode_some(0, 4800, 32, nullptr);
                    t.info(&ti);
                    if (ti.error != 0) break;
                    if (t.orig.first_missing(0, 168) == 168) {
                        progressed = true;
                        break;
                    }
                    int64_t f2 = 0, t2 = 0;
                    if (t.next_fetch(64, &f2, &t2)) {
                        CHECK(f2 >= 0 && t2 > f2 && t2 <= static_cast<int64_t>(bytes.size()));
                        if (f2 == last_from && t2 == last_to) ++same_range;
                        last_from = f2;
                        last_to = t2;
                        CHECK(t.feed(f2, bytes.data() + f2, static_cast<size_t>(t2 - f2)) == XC_OK);
                        if (snapmode) t.evict_if_snapshot(0, snap);
                        else t.evict(0);
                        continue;
                    }
                    if (!worked) break;
                }
                if (!progressed || ti.error != 0 || same_range > 1) {
                    std::printf("  fix8 H2 snap=%d eviction cycles=%d progress=%d err=%d same=%d a=%lld b=%lld last=%lld..%lld\n",
                                snapmode, cycles, progressed ? 1 : 0, (int)ti.error, same_range,
                                (long long)a_abs, (long long)b_abs, (long long)last_from, (long long)last_to);
                }
                CHECK(progressed && ti.error == 0);
                CHECK(cycles < 200 && same_range <= 1);
            }
        }
        // H2 fix9: tied provisional starts at P + kLongWindowAhead (300,000/300,010 ms at P=0) also
        // require evict() to advance past ties so the page-boundary lookahead cluster B is retained.
        if (!pkt10.empty()) {
            auto cp4 = [&](uint64_t t, uint64_t pos) {
                return el(eb::kCuePoint,
                          cat({uint_el(eb::kCueTime, t, 4),
                               el(eb::kCueTrackPositions,
                                  cat({uint_el(0xF7, 1, 1), uint_el(eb::kCueClusterPosition, pos, 4)}))}));
            };
            auto info = info_el(1000000, 400000.0f);
            auto tracks = tracks_el();
            auto ca = el(eb::kCluster, cat({uint_el(eb::kTimecode, 300000, 4), block_el(0, pkt10)}));
            auto cb = el(eb::kCluster, cat({uint_el(eb::kTimecode, 300010, 4), block_el(0, pkt10)}));
            auto cues0 = el(eb::kCues, cat({cp4(300000, 0), cp4(300010, 0)}));
            auto make_file = [&](size_t pad_body) {
                auto pad = el(eb::kVoid, std::vector<uint8_t>(pad_body, 0));
                const uint64_t base = cues0.size() + info.size() + tracks.size() + pad.size();
                auto cues = el(eb::kCues, cat({cp4(300000, base), cp4(300010, base + ca.size())}));
                auto seg = el(eb::kSegment, cat({cues, info, tracks, pad, ca, cb}));
                return cat({el(eb::kEBML, {}), seg});
            };
            auto prelim = make_file(0);
            const int64_t b_off0 = static_cast<int64_t>(prelim.size() - cb.size());
            const int64_t need_pad = 2 * ByteStore::kPage - b_off0;
            CHECK(need_pad > 0);
            const size_t pad_body = need_pad > 0 ? static_cast<size_t>(need_pad) : 0;
            auto bytes = make_file(pad_body);
            const int64_t b_abs = static_cast<int64_t>(bytes.size() - cb.size());
            CHECK(b_abs == 2 * ByteStore::kPage);
            for (int snapmode : {0, 1}) {
                auto sh = std::make_shared<Shared>();
                Track t(9621, sh, 49ll * 1024 * 1024, 0, false);
                CHECK(t.feed(0, bytes.data(), static_cast<size_t>(b_abs)) == XC_OK);
                xc_track_info ti{};
                t.info(&ti);
                CHECK(ti.header_ready && ti.error == 0);
                t.set_role_position_and_bump(kRoleCurrent, 0);
                DecodeSnapshot snap = t.op_snapshot();
                snap.from = 0;
                snap.to = 6000;
                int cycles = 0;
                int same_range = 0;
                int64_t last_from = -1, last_to = -1;
                bool fetched_all_b = false;
                for (; cycles < 64; ++cycles) {
                    int64_t f = 0, to = 0;
                    if (!t.next_fetch(64, &f, &to)) break;
                    CHECK(f >= 0 && to > f && to <= static_cast<int64_t>(bytes.size()));
                    if (f == last_from && to == last_to) ++same_range;
                    last_from = f;
                    last_to = to;
                    CHECK(t.feed(f, bytes.data() + f, static_cast<size_t>(to - f)) == XC_OK);
                    if (snapmode) t.evict_if_snapshot(0, snap);
                    else t.evict(0);
                    std::vector<uint8_t> tmp(cb.size());
                    if (t.read_bytes(b_abs, tmp.data(), tmp.size()) == tmp.size()) {
                        fetched_all_b = true;
                        break;
                    }
                }
                if (!fetched_all_b || same_range > 1 || cycles >= 64) {
                    std::printf("  fix9 H2 snap=%d pa-boundary cycles=%d same=%d all_b=%d a=%lld b=%lld last=%lld..%lld err=%d\n",
                                snapmode, cycles, same_range, fetched_all_b ? 1 : 0, (long long)b_abs,
                                (long long)(b_abs + static_cast<int64_t>(cb.size())), (long long)last_from,
                                (long long)last_to, (int)ti.error);
                }
                CHECK(fetched_all_b);
                CHECK(same_range <= 1);
                CHECK(cycles < 64);
                int64_t f3 = 0, t3 = 0;
                if (t.next_fetch(64, &f3, &t3)) {
                    CHECK(!(f3 < b_abs + static_cast<int64_t>(cb.size()) && t3 > b_abs));
                }
            }
        }
    }

    // Finding M1: sparse endpoint discovery at a sized Segment boundary with a 3-byte trailing Void
    // inside the Segment and another outside must not request bytes past Segment or stall the endpoint.
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        std::vector<uint8_t> blk = {0x81, 0, 0, 0x80};
        blk.insert(blk.end(), pkt.begin(), pkt.end());
        auto bg = el(eb::kBlockGroup, cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, 10000000ull, 8)}));
        auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 1), bg}));
        const std::vector<uint8_t> void3 = {0xEC, 0x81, 0x00};
        auto seg_body = cat({info, tracks, cl, void3});
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, seg_body), void3});
        const int64_t segment_end = static_cast<int64_t>(bytes.size() - void3.size());
        const int64_t tail_off = segment_end - static_cast<int64_t>(void3.size());
        auto sh = std::make_shared<Shared>();
        Track t(9615, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), static_cast<size_t>(tail_off)) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        int fetches = 0;
        int iters = 0;
        bool fetched_outside_segment = false;
        const bool first_worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
        CHECK(first_worked);
        t.info(&ti);
        CHECK(ti.error == 0 && t.orig.first_missing(0, 168) == 168);
        CHECK(ti.duration_samples != 168);
        for (; iters < 100; ++iters) {
            const bool worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
            t.info(&ti);
            if (ti.error != 0) break;
            if (ti.duration_samples == 168 && t.orig.first_missing(0, 168) == 168) break;
            int64_t from = 0, to = 0;
            if (t.next_fetch(64, &from, &to)) {
                CHECK(from >= 0 && to > from && to <= segment_end);
                if (to > segment_end || from >= segment_end) fetched_outside_segment = true;
                CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
                ++fetches;
                continue;
            }
            if (!worked) break;
        }
        if (ti.error != 0 || ti.duration_samples != 168 || fetched_outside_segment) {
            std::printf("  fix8 M1 endpoint iters=%d fetches=%d err=%d dur=%lld outside=%d\n", iters, fetches,
                        (int)ti.error, (long long)ti.duration_samples, fetched_outside_segment ? 1 : 0);
        }
        CHECK(iters < 100 && fetches > 0 && fetches < 10);
        CHECK(!fetched_outside_segment);
        CHECK(ti.error == 0 && ti.duration_samples == 168);
        CHECK(t.orig.first_missing(0, 168) == 168);
        CHECK(!t.decode_some(0, 48000ll * 60, 64, nullptr));
    }

    // Finding 6 (H10 endpoint): trimmed final BlockGroup with trailing Void supplied separately must not
    // reset/re-decode while metadata is missing, and must publish the exact trimmed end once supplied.
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        std::vector<uint8_t> blk = {0x81, 0, 0, 0x80};
        blk.insert(blk.end(), pkt.begin(), pkt.end());
        auto bg = el(eb::kBlockGroup, cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, 10000000ull, 8)}));
        auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 1), bg}));
        auto tail = el(0xECu, std::vector<uint8_t>(16, 0));
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tracks, cl, tail}))});
        const int64_t tail_off = static_cast<int64_t>(bytes.size() - tail.size());
        auto sh = std::make_shared<Shared>();
        Track t(962, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), static_cast<size_t>(tail_off)) == XC_OK);
        const bool first_worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
        CHECK(first_worked);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.error == 0 && t.orig.first_missing(0, 168) == 168);
        CHECK(ti.duration_samples != 168);  // exact endpoint deferred on missing trailing metadata
        CHECK(!t.decode_some(0, 48000ll * 60, 64, nullptr));  // stop instead of reset/re-decode loop
        CHECK(!t.decode_some(0, 48000ll * 60, 64, nullptr));
        CHECK(t.feed(tail_off, bytes.data() + tail_off, tail.size()) == XC_OK);
        t.decode_some(0, 48000ll * 60, 64, nullptr);
        t.info(&ti);
        if (ti.error != 0 || ti.duration_samples != 168) {
            std::printf("  fix8 endpoint tail err=%d dur=%lld\n", (int)ti.error, (long long)ti.duration_samples);
        }
        CHECK(ti.error == 0 && ti.duration_samples == 168);
        CHECK(t.orig.first_missing(0, 168) == 168);
        const int64_t miss = t.host_decode(0, 48000ll * 60, 64);
        CHECK(miss >= 0);
    }

    // Finding 7 (H11): compact one-byte EBML cue headers must charge actual encoded header lengths in
    // playback exactly like the shared probe formula: 8,192 compact points fit exactly at the 1 MiB metadata
    // budget (the old fixed-8-byte charge rejected them), while one extra byte rejects.
    {
        auto make_cues_file = [&](int extra) {
            auto info = info_el(1000000, 9000.0f);
            auto tracks = tracks_el();
            auto c1 = [&](uint8_t id, const std::vector<uint8_t>& body) {
                std::vector<uint8_t> out;
                out.push_back(id);
                out.push_back(static_cast<uint8_t>(0x80u | body.size()));
                out.insert(out.end(), body.begin(), body.end());
                return out;
            };
            const size_t points = 8192;
            auto build_cues = [&](uint64_t base, size_t cluster_size) {
                std::vector<uint8_t> body;
                body.reserve(points * 64);
                for (size_t i = 0; i < points; ++i) {
                    const uint64_t pos = base + i * cluster_size;
                    std::vector<uint8_t> t8(8), p8(8);
                    for (int k = 0; k < 8; ++k) {
                        t8[static_cast<size_t>(k)] = static_cast<uint8_t>((i >> (56 - 8 * k)) & 0xFF);
                        p8[static_cast<size_t>(k)] = static_cast<uint8_t>((pos >> (56 - 8 * k)) & 0xFF);
                    }
                    auto ctime = c1(0xB3, t8);
                    auto pos_el = c1(0xF1, p8);
                    auto track_el = c1(0xF7, {1});
                    std::vector<uint8_t> ignored(static_cast<size_t>(31 + extra), 0);
                    auto ign_el = c1(0xEE, ignored);
                    auto ctp = c1(0xB7, cat({track_el, pos_el, ign_el}));
                    auto point = c1(0xBB, cat({ctime, ctp}));
                    body.insert(body.end(), point.begin(), point.end());
                }
                return el(eb::kCues, body);
            };
            const std::vector<uint8_t> pkt = {0xF8, 0, 0};
            auto cluster0 = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt)}));
            const size_t cluster_size = cluster0.size();
            auto cues0 = build_cues(0, cluster_size);
            const uint64_t base = cues0.size() + info.size() + tracks.size();
            auto cues = build_cues(base, cluster_size);
            CHECK(cues.size() == cues0.size());
            std::vector<uint8_t> clusters;
            clusters.reserve(points * cluster_size);
            for (size_t i = 0; i < points; ++i) {
                auto cl = el(eb::kCluster,
                             cat({uint_el(eb::kTimecode, static_cast<uint64_t>(i), 2), block_el(0, pkt)}));
                clusters.insert(clusters.end(), cl.begin(), cl.end());
            }
            return cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tracks, clusters}))});
        };
        {
            auto bytes = make_cues_file(0);
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            WebmHeader h;
            int64_t a = 0, b = 0;
            std::string err;
            const ParseResult r = parse_header(st, &h, &a, &b, &err);
            if (r != ParseResult::Done) std::printf("  fix8 compact cues accept r=%d err=%s\n", (int)r, err.c_str());
            CHECK(r == ParseResult::Done && h.have_cues && h.clusters.size() == 8192);
        }
        {
            auto bytes = make_cues_file(1);
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            WebmHeader h;
            int64_t a = 0, b = 0;
            std::string err;
            CHECK(parse_header(st, &h, &a, &b, &err) == ParseResult::Error);
        }
    }

    // Finding 8 + Low CRC-32: BlockGroup accepts structurally valid global EBML metadata (Void, CRC-32),
    // with CRC-32 as the unique first child per RFC 8794 section 11.3.1, while late/duplicate/malformed
    // CRC and unknown children reject the cluster.
    {
        WebmHeader h;
        h.track_number = 1;
        h.timecode_scale = 1000000;
        h.pre_skip = 312;
        h.channels = 2;
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        std::vector<uint8_t> blk = {0x81, 0, 0, 0x80};
        blk.insert(blk.end(), pkt.begin(), pkt.end());
        auto mk_cluster = [&](const std::vector<uint8_t>& group_children) {
            return el(eb::kCluster,
                      cat({uint_el(eb::kTimecode, 0, 1), el(eb::kBlockGroup, group_children)}));
        };
        auto good_children = cat({el(eb::kCRC32, std::vector<uint8_t>(4, 0x5A)),
                                  el(eb::kBlock, blk), el(eb::kVoid, std::vector<uint8_t>(5, 0))});
        auto good = mk_cluster(good_children);
        Cluster c;
        CHECK(parse_cluster(good.data(), good.size(), h, &c));
        CHECK(c.packets.size() == 1);
        if (c.packets.size() == 1) CHECK(c.packets[0].frames == 960 && c.packets[0].start == -312);
        auto bad_crc = mk_cluster(cat({el(eb::kCRC32, std::vector<uint8_t>(3, 0)), el(eb::kBlock, blk)}));
        CHECK(!parse_cluster(bad_crc.data(), bad_crc.size(), h, &c));
        CHECK(c.packets.empty());
        auto late_crc = mk_cluster(cat({el(eb::kBlock, blk), el(eb::kCRC32, std::vector<uint8_t>(4, 0x5A))}));
        CHECK(!parse_cluster(late_crc.data(), late_crc.size(), h, &c));
        CHECK(c.packets.empty());
        auto dup_crc = mk_cluster(cat({el(eb::kCRC32, std::vector<uint8_t>(4, 0x5A)),
                                       el(eb::kCRC32, std::vector<uint8_t>(4, 0x5A)), el(eb::kBlock, blk)}));
        CHECK(!parse_cluster(dup_crc.data(), dup_crc.size(), h, &c));
        CHECK(c.packets.empty());
        auto bad_unknown = mk_cluster(cat({el(eb::kBlock, blk), el(0x1254C367u, {})}));
        CHECK(!parse_cluster(bad_unknown.data(), bad_unknown.size(), h, &c));
        CHECK(c.packets.empty());
        // Cluster-level CRC-32 follows the same first-child/uniqueness rule.
        auto cluster_good = el(eb::kCluster,
                               cat({el(eb::kCRC32, std::vector<uint8_t>(4, 0x5A)), uint_el(eb::kTimecode, 0, 1),
                                    el(eb::kSimpleBlock, blk)}));
        CHECK(parse_cluster(cluster_good.data(), cluster_good.size(), h, &c));
        CHECK(c.packets.size() == 1);
        auto cluster_late = el(eb::kCluster,
                               cat({uint_el(eb::kTimecode, 0, 1), el(eb::kSimpleBlock, blk),
                                    el(eb::kCRC32, std::vector<uint8_t>(4, 0x5A))}));
        CHECK(!parse_cluster(cluster_late.data(), cluster_late.size(), h, &c));
        CHECK(c.packets.empty());
        auto cluster_dup = el(eb::kCluster,
                              cat({el(eb::kCRC32, std::vector<uint8_t>(4, 0x5A)),
                                   el(eb::kCRC32, std::vector<uint8_t>(4, 0x5A)),
                                   uint_el(eb::kTimecode, 0, 1), el(eb::kSimpleBlock, blk)}));
        CHECK(!parse_cluster(cluster_dup.data(), cluster_dup.size(), h, &c));
        CHECK(c.packets.empty());
    }

    // Low L1: Segment-level CRC-32 first-child/uniqueness/4-byte size and Tracks/TrackEntry CRC-32
    // validation must agree with strict probe (parse_header rejects the same invalid layouts).
    {
        auto info = info_el(1000000, 60.0f);
        const std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                           0x80, 0xBB, 0, 0, 0, 0, 0};
        const auto track_entry = el(eb::kTrackEntry,
                                    cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                                         el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}),
                                         el(eb::kCodecPrivate, head), uint_el(eb::kCodecDelay, 6500000, 4)}));
        auto tracks = el(eb::kTracks, track_entry);
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt)}));
        auto parse_ok = [&](const std::vector<uint8_t>& bytes) {
            ByteStore st(static_cast<int64_t>(bytes.size()));
            st.write(0, bytes.data(), bytes.size());
            WebmHeader hh;
            int64_t a = 0, b = 0;
            std::string err;
            return parse_header(st, &hh, &a, &b, &err) == ParseResult::Done;
        };
        auto mk_file = [&](const std::vector<uint8_t>& seg_body) {
            return cat({el(eb::kEBML, {}), el(eb::kSegment, seg_body)});
        };
        auto crc = [&](size_t n) { return el(eb::kCRC32, std::vector<uint8_t>(n, 0x5A)); };
        CHECK(parse_ok(mk_file(cat({crc(4), info, tracks, cl}))));
        CHECK(!parse_ok(mk_file(cat({info, crc(4), tracks, cl}))));           // late Segment CRC
        CHECK(!parse_ok(mk_file(cat({crc(4), crc(4), info, tracks, cl}))));   // duplicate Segment CRC
        CHECK(!parse_ok(mk_file(cat({crc(3), info, tracks, cl}))));           // 3-byte Segment CRC
        auto tracks_late_crc = el(eb::kTracks, cat({track_entry, crc(4)}));
        CHECK(!parse_ok(mk_file(cat({info, tracks_late_crc, cl}))));
        auto track_entry_late_crc =
            el(eb::kTrackEntry,
               cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                    el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(eb::kCodecPrivate, head),
                    uint_el(eb::kCodecDelay, 6500000, 4), crc(4)}));
        auto tracks_entry_late = el(eb::kTracks, track_entry_late_crc);
        CHECK(!parse_ok(mk_file(cat({info, tracks_entry_late, cl}))));
        auto tracks_crc_first = el(eb::kTracks, cat({crc(4), track_entry}));
        CHECK(parse_ok(mk_file(cat({info, tracks_crc_first, cl}))));
        // Low 1: post-cluster Segment CRC-32 must be rejected by playback cue validation and no-Cues
        // cluster discovery (matching probe_webm_file; 0xBF can only be the first child of Segment).
        {
            auto mk_cued = [&](bool with_crc) {
                auto c0 = el(eb::kCues, cue_point(0, 0));
                const uint64_t base = c0.size() + info.size() + tracks.size();
                auto cued = el(eb::kCues, cue_point(0, base));
                CHECK(c0.size() == cued.size());
                std::vector<uint8_t> body = cat({cued, info, tracks, cl});
                if (with_crc) {
                    auto trailing = crc(4);
                    body.insert(body.end(), trailing.begin(), trailing.end());
                }
                return mk_file(body);
            };
            CHECK(parse_ok(mk_cued(false)));
            CHECK(!parse_ok(mk_cued(true)));
            auto post_crc = mk_file(cat({info, tracks, cl, crc(4)}));
            ByteStore st(static_cast<int64_t>(post_crc.size()));
            st.write(0, post_crc.data(), post_crc.size());
            WebmHeader hh;
            int64_t nf = 0, nt = 0;
            std::string er;
            CHECK(parse_header(st, &hh, &nf, &nt, &er) == ParseResult::Done);
            WebmClusterGeometry geo;
            int64_t gnf = 0, gnt = 0;
            CHECK(webm_store_cluster_geometry(st, hh.first_cluster, hh.segment_end, &geo, &gnf, &gnt) ==
                  WebmScanResult::Ok);
            int64_t found = -1;
            CHECK(webm_store_find_next_cluster(st, geo.end, hh.segment_end, &found, &nf, &nt) ==
                  WebmScanResult::Invalid);
            auto sh = std::make_shared<Shared>();
            Track t(9712, sh, static_cast<int64_t>(post_crc.size()), 0, false);
            CHECK(t.feed(0, post_crc.data(), post_crc.size()) == XC_OK);
            xc_track_info ti{};
            int calls = 0;
            for (; calls < 8;) {
                ++calls;
                const bool worked = t.decode_some(0, 48000ll * 60, 64, nullptr);
                t.info(&ti);
                if (ti.error != 0 || !worked) break;
            }
            CHECK(calls < 8);
            CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
        }
    }

    // Finding M2: playback and probe share one direct Cues child limit; a mixed body of Void siblings plus
    // one valid CuePoint is accepted at the exact shared boundary and rejected one child past it.
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto mk_file = [&](size_t void_count) {
            auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt)}));
            const auto one_void = el(eb::kVoid, {});
            std::vector<uint8_t> voids;
            voids.reserve(void_count * one_void.size());
            for (size_t i = 0; i < void_count; ++i) {
                voids.insert(voids.end(), one_void.begin(), one_void.end());
            }
            auto cues0 = el(eb::kCues, cat({voids, cue_point(0, 0)}));
            const uint64_t base = cues0.size() + info.size() + tracks.size();
            auto cues = el(eb::kCues, cat({voids, cue_point(0, base)}));
            return cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tracks, cl}))});
        };
        auto accept = mk_file(kWebmMaxCueDirectChildren - 1);
        ByteStore st(static_cast<int64_t>(accept.size()));
        st.write(0, accept.data(), accept.size());
        WebmHeader h;
        int64_t a = 0, b = 0;
        std::string err;
        const ParseResult ar = parse_header(st, &h, &a, &b, &err);
        if (ar != ParseResult::Done) std::printf("  M2 Cues boundary reject err=%s\n", err.c_str());
        CHECK(ar == ParseResult::Done && h.have_cues && h.clusters.size() == 1);
        auto reject = mk_file(kWebmMaxCueDirectChildren);
        ByteStore sr(static_cast<int64_t>(reject.size()));
        sr.write(0, reject.data(), reject.size());
        WebmHeader hr;
        CHECK(parse_header(sr, &hr, &a, &b, &err) == ParseResult::Error);
    }

    // Fix12 H1: pre-skip 936, a fully trimmed leading 20 ms packet at 7 ms followed by presenting packets
    // at 8/28 ms must snap the first presentation to sample 0, continue through the discarded packet, and
    // terminate with exact 1920 samples (no infinite true loop with first_missing=0).
    {
        std::vector<uint8_t> head936 = head;
        head936[10] = static_cast<uint8_t>(936 & 0xFF);
        head936[11] = static_cast<uint8_t>((936 >> 8) & 0xFF);
        auto tr = el(eb::kTracks,
                     el(eb::kTrackEntry,
                        cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                             el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(eb::kCodecPrivate, head936),
                             uint_el(eb::kCodecDelay, 19500000, 4)})));
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto file = [&](const std::vector<uint8_t>& rest) {
            return cat({el(eb::kEBML, {}), el(eb::kSegment, rest)});
        };
        for (int budget : {1, 25, 50, 64}) {
            auto body = cat({uint_el(eb::kTimecode, 7, 2),
                             el(eb::kBlockGroup,
                                cat({el(eb::kBlock, cat({std::vector<uint8_t>{0x81, 0, 0, 0x80}, pkt})),
                                     uint_el(eb::kDiscardPadding, 20000000ull, 8)})),
                             block_el(1, pkt), block_el(21, pkt)});
            auto bytes = file(cat({info_el(1000000, 60.0f), tr, el(eb::kCluster, body)}));
            auto sh = std::make_shared<Shared>();
            Track t(9713, sh, static_cast<int64_t>(bytes.size()), 0, true);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            int true_calls = 0;
            for (int i = 0; i < 100; ++i) {
                true_calls += t.decode_some(0, 48000ll * 60, budget, nullptr) ? 1 : 0;
            }
            xc_track_info ti{};
            t.info(&ti);
            if (ti.error != 0 || ti.duration_samples != 1920 || true_calls > 4 ||
                t.orig.first_missing(0, 1920) != 1920 || t.orig.ready_run(0, 1920) != 1920) {
                std::printf("  fix12 H1 budget=%d true=%d err=%d dur=%lld miss=%lld ready=%lld\n", budget,
                            true_calls, (int)ti.error, (long long)ti.duration_samples,
                            (long long)t.orig.first_missing(0, 1920), (long long)t.orig.ready_run(0, 1920));
            }
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == 1920);
            CHECK(true_calls <= 4);
            CHECK(t.orig.first_missing(0, 1920) == 1920);
            CHECK(t.orig.ready_run(0, 1920) == 1920);
        }
    }

    // Fix12 H2: small-trim normalization must be deterministic across cold seeks, eviction replay and
    // sequential decode; repeated 500 us trims must not accumulate an unfillable >48-sample gap.
    {
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto padded_ns = [&](int rel, uint64_t ns) {
            std::vector<uint8_t> blk = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
            blk.insert(blk.end(), pkt.begin(), pkt.end());
            return el(eb::kBlockGroup,
                      cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, ns, 8)}));
        };
        auto file = [&](const std::vector<uint8_t>& rest) {
            return cat({el(eb::kEBML, {}), el(eb::kSegment, rest)});
        };
        auto mk_simple = [&](int dur_ms, const std::vector<uint8_t>& cluster_body) {
            auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), cluster_body}));
            return file(cat({info_el(1000000, static_cast<float>(dur_ms)), tracks_el(), cl}));
        };
        auto audio = padded_ns(0, 500000ull);
        for (int i = 1; i < 8; ++i) audio = cat({audio, block_el(static_cast<int16_t>(i * 20), pkt)});
        auto bytes8 = mk_simple(160, audio);
        for (int mode = 0; mode < 3; ++mode) {
            auto sh = std::make_shared<Shared>();
            Track t(9714, sh, static_cast<int64_t>(bytes8.size()), 0, false);
            CHECK(t.feed(0, bytes8.data(), bytes8.size()) == XC_OK);
            if (mode == 0) {
                CHECK(t.host_decode(5760, 8 * 960, 64) == 7344);
            } else if (mode == 1) {
                CHECK(t.host_decode(5760, 8 * 960, 64) == 7344);
                t.evict_range(0, 0);
                CHECK(t.host_decode(0, 8 * 960, 64) == 7344);
            } else {
                CHECK(t.host_decode(0, 8 * 960, 64) == 7344);
            }
            xc_track_info ti{};
            t.info(&ti);
            const int64_t check_from = mode == 0 ? 5760 : 0;
            const int64_t check_len = 7344 - check_from;
            if (ti.error != 0 || ti.duration_samples != 7344 ||
                t.orig.first_missing(check_from, 7344) != 7344 ||
                t.orig.ready_run(check_from, check_len) != check_len) {
                std::printf("  fix12 H2 mode=%d err=%d dur=%lld miss=%lld ready=%lld\n", mode, (int)ti.error,
                            (long long)ti.duration_samples, (long long)t.orig.first_missing(check_from, 7344),
                            (long long)t.orig.ready_run(check_from, check_len));
            }
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == 7344);
            CHECK(t.orig.first_missing(check_from, 7344) == 7344);
            CHECK(t.orig.ready_run(check_from, check_len) == check_len);
        }
        auto repeated = mk_simple(
            100, cat({padded_ns(0, 500000ull), padded_ns(20, 500000ull), padded_ns(40, 500000ull),
                      padded_ns(60, 500000ull), block_el(80, pkt)}));
        {
            auto sh = std::make_shared<Shared>();
            Track t(9715, sh, static_cast<int64_t>(repeated.size()), 0, false);
            CHECK(t.feed(0, repeated.data(), repeated.size()) == XC_OK);
            bool finished = false;
            for (int i = 0; i < 16 && !finished; ++i) {
                t.decode_some(0, 48000ll * 60, 50, nullptr);
                xc_track_info ti{};
                t.info(&ti);
                if (ti.duration_samples == 4392 && t.orig.first_missing(0, 4392) == 4392 &&
                    t.orig.ready_run(0, 4392) == 4392 && ti.error == 0) {
                    finished = true;
                }
            }
            xc_track_info ti{};
            t.info(&ti);
            CHECK(finished);
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == 4392);
            CHECK(t.orig.first_missing(0, 4392) == 4392);
            CHECK(t.orig.ready_run(0, 4392) == 4392);
        }
        // 62-second indexed stream with a 500 us trim on the first packet, production max_packets=50
        // and eviction policy: cold seek near the end and replay from zero must publish/cover exact 2,975,664.
        {
            std::vector<std::vector<uint8_t>> clusters;
            std::vector<uint8_t> all_clusters;
            for (int i = 0; i < 31; ++i) {
                std::vector<uint8_t> body;
                for (int j = 0; j < 100; ++j) {
                    auto bl = (i == 0 && j == 0) ? padded_ns(0, 500000ull)
                                                 : block_el(static_cast<int16_t>(j * 20), pkt);
                    body.insert(body.end(), bl.begin(), bl.end());
                }
                auto c = el(eb::kCluster, cat({uint_el(eb::kTimecode, static_cast<uint64_t>(i * 2000), 2), body}));
                clusters.push_back(c);
                all_clusters.insert(all_clusters.end(), c.begin(), c.end());
            }
            auto mk_cues = [&](uint64_t base) {
                std::vector<uint8_t> body;
                uint64_t pos = base;
                for (int i = 0; i < 31; ++i) {
                    auto cp = cue_point(static_cast<uint64_t>(i * 2000), pos);
                    body.insert(body.end(), cp.begin(), cp.end());
                    pos += clusters[static_cast<size_t>(i)].size();
                }
                return el(eb::kCues, body);
            };
            auto info = info_el(1000000, 62000.0f);
            auto tracks = tracks_el();
            auto cues = mk_cues(static_cast<uint64_t>(mk_cues(0).size() + info.size() + tracks.size()));
            auto bytes = file(cat({info, tracks, cues, all_clusters}));
            auto sh = std::make_shared<Shared>();
            Track t(9716, sh, static_cast<int64_t>(bytes.size()), 0, true);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            t.set_role_and_bump(kRoleCurrent);
            const int64_t exact = 2975664;
            auto advance = [&](int64_t start, int calls) {
                t.set_role_position_and_bump(t.op_role(), start);
                int progress = 0;
                for (int i = 0; i < calls; ++i) {
                    progress += t.decode_some(start, start + 48000ll * 60, 50, nullptr) ? 1 : 0;
                    t.evict(start);
                }
                return progress;
            };
            CHECK(advance(61 * 48000, 4) > 0);
            CHECK(advance(0, 1) > 0);
            for (int i = 0; i < 65; ++i) t.decode_some(960, 960 + 48000ll * 60, 50, nullptr);
            t.evict(960);
            CHECK(advance(3 * 48000, 4) > 0);
            advance(61 * 48000, 8);
            xc_track_info ti{};
            t.info(&ti);
            if (ti.error != 0 || ti.duration_samples != exact ||
                t.orig.first_missing(2975040, exact) != exact ||
                t.orig.ready_run(2975040, exact - 2975040) != exact - 2975040) {
                std::printf("  fix12 H2 62s err=%d dur=%lld exact=%lld miss=%lld ready=%lld\n", (int)ti.error,
                            (long long)ti.duration_samples, (long long)exact,
                            (long long)t.orig.first_missing(2975040, exact),
                            (long long)t.orig.ready_run(2975040, exact - 2975040));
            }
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == exact);
            CHECK(t.orig.first_missing(2975040, exact) == exact);
            CHECK(t.orig.ready_run(2975040, exact - 2975040) == exact - 2975040);
        }
    }

    // Fix12 H3a: cold seek to 500 ms in a 30 x 20 ms laced 550 ms padded fixture (declared 600 ms) must
    // publish the exact 2,088-sample endpoint even though the seek lands among trailing discarded packets.
    {
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        std::vector<uint8_t> blk = {0x81, 0, 0, static_cast<uint8_t>(0x80 | (2 << 1)), 29};
        for (int i = 0; i < 30; ++i) blk.insert(blk.end(), pkt.begin(), pkt.end());
        auto bg = el(eb::kBlockGroup,
                     cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, 550000000ull, 8)}));
        auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), bg}));
        auto bytes = cat({el(eb::kEBML, {}),
                          el(eb::kSegment, cat({info_el(1000000, 600.0f), tracks_el(), cl}))});
        auto sh = std::make_shared<Shared>();
        Track t(9717, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        xc_track_info ti{};
        for (int i = 0; i < 8; ++i) t.decode_some(24000, 48000ll * 60, 50, nullptr);
        t.info(&ti);
        if (ti.error != 0 || ti.duration_samples != 2088) {
            std::printf("  fix12 H3a cold err=%d dur=%lld\n", (int)ti.error, (long long)ti.duration_samples);
        }
        CHECK(ti.error == 0 && !t.has_error());
        CHECK(ti.duration_samples == 2088);
        CHECK(t.host_decode(0, 48000ll * 60, 64) == 2088);
        t.info(&ti);
        CHECK(ti.error == 0 && ti.duration_samples == 2088);
        CHECK(t.orig.first_missing(0, 2088) == 2088);
        CHECK(t.orig.ready_run(0, 2088) == 2088);
    }

    // Fix12 H3b: a cued stream ending in a video-only cluster must execute endpoint finalization from
    // the last presenting audio packet across empty clusters (matching the uncued result 1,128).
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        auto track1 = std::vector<uint8_t>(tracks.begin() + 12, tracks.end());
        auto track2 = el(eb::kTrackEntry,
                         cat({uint_el(eb::kTrackNumber, 2, 1), uint_el(eb::kTrackType, 1, 1),
                              el(eb::kCodecID, {'V', '_', 'V', 'P', '9'})}));
        auto av = el(eb::kTracks, cat({track1, track2}));
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        std::vector<uint8_t> pblk = {0x81, 0, 20, 0x80};
        pblk.insert(pblk.end(), pkt.begin(), pkt.end());
        auto padded = el(eb::kBlockGroup,
                         cat({el(eb::kBlock, pblk), uint_el(eb::kDiscardPadding, 10000000ull, 8)}));
        auto c0 = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt), padded}));
        auto c1 = el(eb::kCluster,
                     cat({uint_el(eb::kTimecode, 40, 2), el(eb::kSimpleBlock, {0x82, 0, 0, 0x80, 0})}));
        auto mk_cued = [&](const std::vector<uint8_t>& tr) {
            auto mk_cues = [&](uint64_t base) {
                return el(eb::kCues, cat({cue_point(0, base), cue_point(40, base + c0.size())}));
            };
            auto cues = mk_cues(static_cast<uint64_t>(mk_cues(0).size() + info.size() + tr.size()));
            return cat({el(eb::kEBML, {}), el(eb::kSegment, cat({cues, info, tr, c0, c1}))});
        };
        for (int mode = 0; mode < 2; ++mode) {
            auto bytes = mode == 0 ? mk_cued(av)
                                   : cat({el(eb::kEBML, {}),
                                          el(eb::kSegment, cat({info, av, c0, c1}))});
            auto sh = std::make_shared<Shared>();
            Track t(9718, sh, static_cast<int64_t>(bytes.size()), 0, false);
            CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
            for (int i = 0; i < 8; ++i) t.decode_some(0, 48000ll * 60, 64, nullptr);
            xc_track_info ti{};
            t.info(&ti);
            if (ti.error != 0 || ti.duration_samples != 1128 || t.orig.first_missing(0, 1128) != 1128 ||
                t.orig.ready_run(0, 1128) != 1128) {
                std::printf("  fix12 H3b mode=%d err=%d dur=%lld miss=%lld ready=%lld\n", mode, (int)ti.error,
                            (long long)ti.duration_samples, (long long)t.orig.first_missing(0, 1128),
                            (long long)t.orig.ready_run(0, 1128));
            }
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == 1128);
            CHECK(t.orig.first_missing(0, 1128) == 1128);
            CHECK(t.orig.ready_run(0, 1128) == 1128);
        }
    }

    // Fix12 H4: a 200 s uncued stream with a 30 s preload limit and a 10 s decode window must not fetch
    // past the discovered cluster frontier/preload window for either small or large request chunks.
    {
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        std::vector<uint8_t> cs;
        for (int i = 0; i < 5000; ++i) {
            auto c = el(eb::kCluster,
                        cat({uint_el(eb::kTimecode, static_cast<uint64_t>(i * 40), 4), block_el(0, pkt),
                             block_el(20, pkt)}));
            cs.insert(cs.end(), c.begin(), c.end());
        }
        auto bytes = cat({el(eb::kEBML, {}),
                          el(eb::kSegment, cat({info_el(1000000, 200000.0f), tracks_el(), cs}))});
        const int64_t compressed_audio = static_cast<int64_t>(cs.size());
        CHECK(compressed_audio == 285000);
        for (int chunk : {64, 1024 * 1024}) {
            auto sh = std::make_shared<Shared>();
            Track t(9719, sh, static_cast<int64_t>(bytes.size()), 0, true);
            t.set_fetch_limit_ms(30000);
            t.set_role_and_bump(kRoleNext);
            const int64_t header_len = static_cast<int64_t>(bytes.size()) - compressed_audio;
            CHECK(t.feed(0, bytes.data(), static_cast<size_t>(header_len + 57)) == XC_OK);
            int64_t fetched = 57;
            int iters = 0;
            bool stopped = false;
            for (; iters < 10000; ++iters) {
                const bool worked = t.decode_some(0, 480000, 25, nullptr);
                t.evict(0);
                int64_t lo = 0, hi = 0;
                if (!t.next_fetch(chunk, &lo, &hi)) {
                    if (!worked) {
                        stopped = true;
                        break;
                    }
                    continue;
                }
                CHECK(lo >= 0 && hi > lo && hi <= static_cast<int64_t>(bytes.size()));
                fetched += hi - lo;
                CHECK(t.feed(lo, bytes.data() + lo, static_cast<size_t>(hi - lo)) == XC_OK);
            }
            xc_track_info ti{};
            t.info(&ti);
            if (!stopped || ti.error != 0 || fetched >= compressed_audio / 2 || fetched > 60000) {
                std::printf("  fix12 H4 chunk=%d stopped=%d iters=%d fetched=%lld/%lld err=%d\n", chunk,
                            stopped ? 1 : 0, iters, (long long)fetched, (long long)compressed_audio,
                            (int)ti.error);
            }
            CHECK(stopped);
            CHECK(iters < 10000);
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(fetched > 0 && fetched < compressed_audio / 2);
            CHECK(fetched <= 60000);
        }
    }

    // Fix12 M1: a 65,537-byte indexed header with a 20 ms preload limit must request only up to the
    // declared header element end when the final header byte is missing (no 64 KiB expansion across clusters).
    {
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto info = info_el(1000000, 40000.0f);
        auto tracks = tracks_el();
        auto cl0 = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt), block_el(20, pkt)}));
        auto mk_cues = [&](uint64_t base) {
            std::vector<uint8_t> body;
            for (int i = 0; i < 1000; ++i) {
                auto cp = cue_point(static_cast<uint64_t>(i * 40),
                                    base + static_cast<uint64_t>(i) * cl0.size());
                body.insert(body.end(), cp.begin(), cp.end());
            }
            return el(eb::kCues, body);
        };
        const uint64_t base = 65536 + 1 - 24;
        auto cues0 = mk_cues(0);
        const int64_t fill_len = static_cast<int64_t>(base) - static_cast<int64_t>(info.size()) -
                                 static_cast<int64_t>(tracks.size()) - static_cast<int64_t>(cues0.size()) - 9;
        CHECK(fill_len > 0);
        auto fill = el(eb::kVoid, std::vector<uint8_t>(static_cast<size_t>(fill_len), 0));
        auto cues = mk_cues(base);
        std::vector<uint8_t> cs;
        for (int i = 0; i < 1000; ++i) {
            auto c = el(eb::kCluster,
                        cat({uint_el(eb::kTimecode, static_cast<uint64_t>(i * 40), 2), block_el(0, pkt),
                             block_el(20, pkt)}));
            cs.insert(cs.end(), c.begin(), c.end());
        }
        auto bytes = cat({el(eb::kEBML, {}),
                          el(eb::kSegment, cat({fill, cues, info, tracks, cs}))});
        auto sh = std::make_shared<Shared>();
        Track t(9720, sh, static_cast<int64_t>(bytes.size()), 0, true);
        t.set_fetch_limit_ms(20);
        std::vector<std::pair<int64_t, int64_t>> reqs;
        for (int i = 0; i < 6; ++i) {
            int64_t from = 0, to = 0;
            if (!t.next_fetch(256 * 1024, &from, &to)) break;
            reqs.emplace_back(from, to);
            CHECK(t.feed(from, bytes.data() + from, static_cast<size_t>(to - from)) == XC_OK);
            t.decode_some(0, 480000, 25, nullptr);
            xc_track_info ti{};
            t.info(&ti);
            if (ti.header_ready && i >= 2) break;
        }
        CHECK(reqs.size() >= 2);
        if (reqs.size() >= 2) {
            CHECK(reqs[0].first == 0 && reqs[0].second == 65536);
            CHECK(reqs[1].first == 65536);
            CHECK(reqs[1].second > reqs[1].first && reqs[1].second <= 65537);
        }
        if (reqs.size() >= 3) {
            CHECK(reqs[2].second - reqs[2].first <= 64);
            CHECK(reqs[2].second < static_cast<int64_t>(bytes.size()));
        }
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
    }

    // Fix12 M2: a cold seek into a 0 ms -> 4,000 ms gap with max_packets=1 must preserve the in-progress
    // seek cursor across budget boundaries and report XC_ERR_FORMAT instead of resetting/returning true forever.
    {
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto c0 = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt)}));
        auto c1 = el(eb::kCluster, cat({uint_el(eb::kTimecode, 4000, 2), block_el(0, pkt)}));
        auto bytes = cat({el(eb::kEBML, {}),
                          el(eb::kSegment, cat({info_el(1000000, 4200.0f), tracks_el(), c0, c1}))});
        auto sh = std::make_shared<Shared>();
        Track t(9721, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        int calls = 0;
        xc_track_info ti{};
        for (; calls < 8; ++calls) {
            const bool worked = t.decode_some(144000, 145000, 1, nullptr);
            t.info(&ti);
            if (ti.error != 0 || !worked) break;
        }
        CHECK(calls < 8);
        CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
    }

    // Fix12 L1: late CRC-32 inside a following video TrackEntry must be rejected by playback exactly like
    // strict probing, while retaining the first selected Opus track when all entries are structurally valid.
    {
        auto info = info_el(1000000, 60.0f);
        auto tracks = tracks_el();
        auto crc = el(eb::kCRC32, std::vector<uint8_t>(4, 0x5A));
        auto track1 = std::vector<uint8_t>(tracks.begin() + 12, tracks.end());
        auto track2 = el(eb::kTrackEntry,
                         cat({uint_el(eb::kTrackNumber, 2, 1), uint_el(eb::kTrackType, 1, 1),
                              el(eb::kCodecID, {'V', '_', 'V', 'P', '9'})}));
        auto track2bad = el(eb::kTrackEntry,
                            cat({uint_el(eb::kTrackNumber, 2, 1), crc, uint_el(eb::kTrackType, 1, 1),
                                 el(eb::kCodecID, {'V', '_', 'V', 'P', '9'})}));
        auto av = el(eb::kTracks, cat({track1, track2}));
        auto avbad = el(eb::kTracks, cat({track1, track2bad}));
        auto avbad_first = el(eb::kTracks, cat({track2bad, track1}));
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto cl = el(eb::kCluster, cat({uint_el(eb::kTimecode, 0, 2), block_el(0, pkt)}));
        auto mk = [&](const std::vector<uint8_t>& tr) {
            return cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tr, cl}))});
        };
        auto parse_ok = [&](const std::vector<uint8_t>& b, WebmHeader* out) {
            ByteStore st(static_cast<int64_t>(b.size()));
            st.write(0, b.data(), b.size());
            WebmHeader hh;
            int64_t nfa = 0, ntb = 0;
            std::string err;
            const ParseResult pr = parse_header(st, &hh, &nfa, &ntb, &err);
            if (out && pr == ParseResult::Done) *out = hh;
            return pr == ParseResult::Done;
        };
        WebmHeader good_h;
        const auto good = mk(av);
        CHECK(parse_ok(good, &good_h));
        CHECK(good_h.track_number == 1 && good_h.channels == 2);
        auto good_track = std::make_shared<Shared>();
        Track gt(9722, good_track, static_cast<int64_t>(good.size()), 0, false);
        CHECK(gt.feed(0, good.data(), good.size()) == XC_OK);
        for (const auto& bad_bytes : {mk(avbad), mk(avbad_first)}) {
            CHECK(!parse_ok(bad_bytes, nullptr));
            auto sh = std::make_shared<Shared>();
            Track t(9723, sh, static_cast<int64_t>(bad_bytes.size()), 0, false);
            const int rc = t.feed(0, bad_bytes.data(), bad_bytes.size());
            xc_track_info ti{};
            t.info(&ti);
            CHECK(rc == XC_ERR_FORMAT);
            CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
        }
    }

    // Astra fix12 re-review shared WebM helpers.
    {
        const std::vector<uint8_t> pkt = {0xF8, 0, 0};
        auto padded_block = [&](int rel, uint64_t ns) {
            std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
            b.insert(b.end(), pkt.begin(), pkt.end());
            return el(eb::kBlockGroup, cat({el(eb::kBlock, b), uint_el(eb::kDiscardPadding, ns, 8)}));
        };
        auto make_cl = [&](int tc, const std::vector<uint8_t>& body) {
            return el(eb::kCluster, cat({uint_el(eb::kTimecode, static_cast<uint64_t>(tc), 2), body}));
        };
        auto audio_n = [&](int count, uint64_t trim_ns = 0) {
            std::vector<uint8_t> body;
            for (int i = 0; i < count; ++i) {
                auto bl = (i == 0 && trim_ns) ? padded_block(0, trim_ns)
                                              : block_el(static_cast<int16_t>(i * 20), pkt);
                body.insert(body.end(), bl.begin(), bl.end());
            }
            return body;
        };
        auto webm_file = [&](const std::vector<uint8_t>& rest) {
            return cat({el(eb::kEBML, {}), el(eb::kSegment, rest)});
        };
        auto simple_file = [&](const std::vector<uint8_t>& clusters, int dur_ms) {
            return webm_file(cat({info_el(1000000, static_cast<float>(dur_ms)), tracks_el(), clusters}));
        };
        auto cue_file = [&](const std::vector<std::vector<uint8_t>>& clusters, const std::vector<int>& times,
                            int dur_ms) {
            auto info = info_el(1000000, static_cast<float>(dur_ms));
            auto tr = tracks_el();
            auto cues = [&](uint64_t base) {
                std::vector<uint8_t> body;
                for (size_t i = 0; i < clusters.size(); ++i) {
                    auto cp = cue_point(static_cast<uint64_t>(times[i]), base);
                    body.insert(body.end(), cp.begin(), cp.end());
                    base += clusters[i].size();
                }
                return el(eb::kCues, body);
            };
            auto body = cat({info, tr, cues(cues(0).size() + info.size() + tr.size())});
            for (const auto& c : clusters) body.insert(body.end(), c.begin(), c.end());
            return webm_file(body);
        };
        auto play_n = [&](Track& t, int from, int budget, int calls) {
            int worked = 0;
            for (int i = 0; i < calls; ++i) {
                worked += t.decode_some(from, 10000000, budget, nullptr) ? 1 : 0;
            }
            return worked;
        };

        // Astra2033 H1: anchored continuation must not suppress a fresh replay after PCM eviction.
        for (uint64_t trim_ns : {0ull, 500000ull}) {
            auto b = simple_file(make_cl(0, audio_n(8, trim_ns)), 160);
            auto sh = std::make_shared<Shared>();
            Track t(9730, sh, static_cast<int64_t>(b.size()), 0, false);
            CHECK(t.feed(0, b.data(), b.size()) == XC_OK);
            const int64_t expected = trim_ns ? 7344 : 7368;
            CHECK(t.host_decode(0, 7680, 64) == expected);
            t.evict_range(0, 0);
            CHECK(t.host_decode(0, 7680, 64) == expected);
            CHECK(play_n(t, 0, 50, 10) == 0);
            xc_track_info ti{};
            t.info(&ti);
            if (ti.error != 0 || ti.duration_samples != expected ||
                t.orig.first_missing(0, expected) != expected ||
                t.orig.ready_run(0, expected) != expected) {
                std::printf("  astra2033 H1 trim=%llu err=%d dur=%lld miss=%lld ready=%lld\n",
                            (unsigned long long)trim_ns, (int)ti.error, (long long)ti.duration_samples,
                            (long long)t.orig.first_missing(0, expected),
                            (long long)t.orig.ready_run(0, expected));
            }
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == expected);
            CHECK(t.orig.first_missing(0, expected) == expected);
            CHECK(t.orig.ready_run(0, expected) == expected);
        }

        // Astra2033 H2: sparse cold seek must wait for unavailable prefix trim metadata instead of
        // committing C at the wrong offset/duration; after backfill replay is identical to dense decode.
        {
            auto a = make_cl(0, audio_n(8, 500000));
            auto c = make_cl(160, audio_n(8));
            auto b = cue_file({a, c}, {0, 160}, 320);
            const int start = static_cast<int>(b.size() - a.size() - c.size());
            // Direct sparse seek with C resident and A's trim metadata missing.
            {
                auto sh = std::make_shared<Shared>();
                Track t(9731, sh, static_cast<int64_t>(b.size()), 0, false);
                CHECK(t.feed(0, b.data(), static_cast<size_t>(start + 23)) == XC_OK);
                CHECK(t.feed(start + static_cast<int>(a.size()),
                             b.data() + start + static_cast<int>(a.size()), c.size()) == XC_OK);
                CHECK(play_n(t, 11520, 50, 10) == 0);
                xc_track_info ti{};
                t.info(&ti);
                CHECK(ti.error == 0 && !t.has_error());
                CHECK(ti.duration_samples != 15048);  // never latch the wrong sparse timeline
                CHECK(t.orig.first_missing(0, 15048) == 0);  // no PCM committed at the wrong offset
                int64_t lo = 0, hi = 0;
                const bool got = t.next_fetch(1024, &lo, &hi);
                CHECK(got);
                if (got) {
                    CHECK(lo >= start + 23 && lo < start + static_cast<int64_t>(a.size()));
                    CHECK(hi > lo && hi <= start + static_cast<int64_t>(a.size()));
                }
            }
            // Normal seek path: the fetcher selects C before backfilling A.
            {
                auto sh = std::make_shared<Shared>();
                Track t(9732, sh, static_cast<int64_t>(b.size()), 0, true);
                CHECK(t.feed(0, b.data(), static_cast<size_t>(start + 23)) == XC_OK);
                t.set_role_position_and_bump(kRoleCurrent, 12480);
                int64_t lo = 0, hi = 0;
                const int c_off = start + static_cast<int>(a.size());
                CHECK(t.next_fetch(1024, &lo, &hi));
                CHECK(lo >= c_off && lo < c_off + static_cast<int64_t>(c.size()));
                CHECK(t.feed(lo, b.data() + lo, static_cast<size_t>(hi - lo)) == XC_OK);
                CHECK(play_n(t, 12480, 50, 10) == 0);
                CHECK(t.orig.first_missing(0, 15048) == 0);
                const bool back = t.next_fetch(1024, &lo, &hi);
                CHECK(back);
                if (back) {
                    CHECK(lo < start + static_cast<int64_t>(a.size()) &&
                          hi > start + 23);
                }
                CHECK(t.feed(start, b.data() + start, a.size()) == XC_OK);
                t.evict_range(0, 0);
                CHECK(play_n(t, 0, 50, 10) > 0);
                xc_track_info ti{};
                t.info(&ti);
                CHECK(ti.error == 0 && ti.duration_samples == 15024);
                CHECK(t.orig.first_missing(0, 15024) == 15024);
                CHECK(t.orig.ready_run(0, 15024) == 15024);
            }
            {
                auto sh = std::make_shared<Shared>();
                Track dense(9733, sh, static_cast<int64_t>(b.size()), 0, false);
                CHECK(dense.feed(0, b.data(), b.size()) == XC_OK);
                CHECK(play_n(dense, 0, 50, 10) > 0);
                xc_track_info ti{};
                dense.info(&ti);
                CHECK(ti.error == 0 && ti.duration_samples == 15024);
                CHECK(dense.orig.first_missing(0, 15024) == 15024);
                CHECK(dense.orig.ready_run(0, 15024) == 15024);
            }
        }

        // Astra2033 H3/M2/L1: sparse discarded-tail endpoint must not fall back to an unrelated
        // decoder high-water mark; missing metadata is scheduled; complete all-discarded reports format error.
        {
            auto a = make_cl(0, audio_n(8));
            auto c = make_cl(160, audio_n(145));
            auto d = make_cl(3060, padded_block(0, 160000000ull));
            auto b = cue_file({a, c, d}, {0, 160, 3060}, 3220);
            const int start = static_cast<int>(b.size() - c.size() - d.size());
            auto sh = std::make_shared<Shared>();
            Track t(9734, sh, static_cast<int64_t>(b.size()), 0, false);
            CHECK(t.feed(0, b.data(), static_cast<size_t>(start)) == XC_OK);
            t.decode_some(0, 960, 2, nullptr);
            CHECK(t.feed(start + static_cast<int>(c.size()),
                         b.data() + start + static_cast<int>(c.size()), d.size()) == XC_OK);
            CHECK(play_n(t, 151680, 25, 10) == 0);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples != 1608);
            // Backward discovery of the missing middle cluster must be scheduled when playhead is in the tail.
            t.set_role_position_and_bump(kRoleCurrent, 151680);
            int64_t lo = 0, hi = 0;
            const bool scheduled = t.next_fetch(1024, &lo, &hi);
            CHECK(scheduled);
            if (scheduled) {
                CHECK(lo < start + static_cast<int64_t>(c.size()) &&
                      hi > start);
            }
            CHECK(t.feed(start, b.data() + start, c.size()) == XC_OK);
            t.evict_range(0, 0);
            CHECK(play_n(t, 0, 50, 10) > 0);
            t.info(&ti);
            if (ti.error != 0 || ti.duration_samples != 146568 ||
                t.orig.first_missing(0, 146568) != 146568 ||
                t.orig.ready_run(0, 146568) != 146568) {
                std::printf("  astra2033 H3 replay err=%d dur=%lld miss=%lld ready=%lld\n", (int)ti.error,
                            (long long)ti.duration_samples, (long long)t.orig.first_missing(0, 146568),
                            (long long)t.orig.ready_run(0, 146568));
            }
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == 146568);
            CHECK(t.orig.first_missing(0, 146568) == 146568);
            CHECK(t.orig.ready_run(0, 146568) == 146568);
            {
                auto sh2 = std::make_shared<Shared>();
                Track dense(9735, sh2, static_cast<int64_t>(b.size()), 0, false);
                CHECK(dense.feed(0, b.data(), b.size()) == XC_OK);
                CHECK(play_n(dense, 0, 50, 10) > 0);
                dense.info(&ti);
                CHECK(ti.error == 0 && ti.duration_samples == 146568);
                CHECK(dense.orig.first_missing(0, 146568) == 146568);
                CHECK(dense.orig.ready_run(0, 146568) == 146568);
            }
        }
        {
            auto b = simple_file(make_cl(0, padded_block(0, 20000000ull)), 20);
            auto sh = std::make_shared<Shared>();
            Track t(9736, sh, static_cast<int64_t>(b.size()), 0, false);
            CHECK(t.feed(0, b.data(), b.size()) == XC_OK);
            play_n(t, 0, 50, 10);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
        }

        // Astra2033 H4: leading presentation normalization clips pre-skip and normalizes the first
        // audible packet to canonical origin independent of requested `need`, including endpoint calc.
        {
            std::vector<uint8_t> head936 = head;
            head936[10] = static_cast<uint8_t>(936 & 0xFF);
            head936[11] = static_cast<uint8_t>((936 >> 8) & 0xFF);
            auto tr = el(eb::kTracks,
                         el(eb::kTrackEntry,
                            cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                                 el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(eb::kCodecPrivate, head936),
                                 uint_el(eb::kCodecDelay, 19500000, 4)})));
            auto mk_lead = [&](bool two_presenting) {
                std::vector<uint8_t> body = padded_block(0, 20000000ull);
                auto b1 = block_el(1, pkt);
                body.insert(body.end(), b1.begin(), b1.end());
                if (two_presenting) {
                    auto b2 = block_el(21, pkt);
                    body.insert(body.end(), b2.begin(), b2.end());
                }
                return webm_file(cat({info_el(1000000, 60.0f), tr,
                                      make_cl(7, body)}));
            };
            {
                auto b = mk_lead(false);
                auto sh = std::make_shared<Shared>();
                Track t(9737, sh, static_cast<int64_t>(b.size()), 0, false);
                CHECK(t.feed(0, b.data(), b.size()) == XC_OK);
                CHECK(play_n(t, 0, 50, 10) > 0);
                xc_track_info ti{};
                t.info(&ti);
                CHECK(ti.error == 0 && ti.duration_samples == 960);
                CHECK(t.orig.first_missing(0, 960) == 960);
                CHECK(t.orig.ready_run(0, 960) == 960);
            }
            {
                auto b = mk_lead(true);
                auto sh = std::make_shared<Shared>();
                Track t(9738, sh, static_cast<int64_t>(b.size()), 0, false);
                CHECK(t.feed(0, b.data(), b.size()) == XC_OK);
                CHECK(t.host_decode(480, 1920, 64) == 1920);
                xc_track_info ti{};
                t.info(&ti);
                CHECK(ti.error == 0 && ti.duration_samples == 1920);
                CHECK(t.orig.first_missing(0, 1920) == 1920);
                CHECK(t.orig.ready_run(0, 1920) == 1920);
                CHECK(t.orig.ready_run(480, 1440) == 1440);
            }
            for (uint64_t ns : {500000ull, 10000000ull, 20000000ull}) {
                std::vector<uint8_t> body = padded_block(0, ns);
                auto b8 = block_el(8, pkt);
                auto b28 = block_el(28, pkt);
                body.insert(body.end(), b8.begin(), b8.end());
                body.insert(body.end(), b28.begin(), b28.end());
                auto b = webm_file(cat({info_el(1000000, 60.0f), tr, make_cl(0, body)}));
                auto sh = std::make_shared<Shared>();
                Track t(9739, sh, static_cast<int64_t>(b.size()), 0, false);
                CHECK(t.feed(0, b.data(), b.size()) == XC_OK);
                CHECK(play_n(t, 0, 50, 10) > 0);
                xc_track_info ti{};
                t.info(&ti);
                if (ti.error != 0 || ti.duration_samples != 1920 ||
                    t.orig.first_missing(0, 1920) != 1920 ||
                    t.orig.ready_run(0, 1920) != 1920) {
                    std::printf("  astra2033 H4 ns=%llu err=%d dur=%lld miss=%lld ready=%lld\n",
                                (unsigned long long)ns, (int)ti.error, (long long)ti.duration_samples,
                                (long long)t.orig.first_missing(0, 1920),
                                (long long)t.orig.ready_run(0, 1920));
                }
                CHECK(ti.error == 0 && !t.has_error());
                CHECK(ti.duration_samples == 1920);
                CHECK(t.orig.first_missing(0, 1920) == 1920);
                CHECK(t.orig.ready_run(0, 1920) == 1920);
            }
        }

        // Astra2033 H5: uncued preload with incomplete first-cluster geometry may issue only bounded
        // structural requests until the cluster boundary is proven (never the rest of the file).
        {
            std::vector<uint8_t> cs;
            for (int i = 0; i < 1000; ++i) {
                auto one = make_cl(40 * i, audio_n(2));
                cs.insert(cs.end(), one.begin(), one.end());
            }
            auto base_file = simple_file(cs, 40000);
            const int start = static_cast<int>(base_file.size() - cs.size());
            auto fill = el(eb::kVoid, std::vector<uint8_t>(static_cast<size_t>(65536 - 12 - start - 9), 0));
            auto bytes = simple_file(cat({fill, cs}), 40000);
            CHECK(bytes.size() > 100000);
            for (int limit_ms : {20, 30000}) {
                auto sh = std::make_shared<Shared>();
                Track t(9740, sh, static_cast<int64_t>(bytes.size()), 0, true);
                t.set_fetch_limit_ms(limit_ms);
                int64_t lo = 0, hi = 0;
                CHECK(t.next_fetch(256 * 1024, &lo, &hi));
                CHECK(lo == 0 && hi == 65536);
                CHECK(t.feed(lo, bytes.data() + lo, static_cast<size_t>(hi - lo)) == XC_OK);
                const bool second = t.next_fetch(1024 * 1024, &lo, &hi);
                if (second) {
                    if (lo < 65536 || hi > 65579 || hi - lo > 1024) {
                        std::printf("  astra2033 H5 limit=%d second=[%lld,%lld)\n", limit_ms, (long long)lo,
                                    (long long)hi);
                    }
                    CHECK(lo >= 65536);
                    CHECK(hi <= 65579);
                    CHECK(hi - lo <= 1024);
                    CHECK(hi < static_cast<int64_t>(bytes.size()));
                    CHECK(t.feed(lo, bytes.data() + lo, static_cast<size_t>(hi - lo)) == XC_OK);
                    if (t.next_fetch(1024 * 1024, &lo, &hi)) {
                        CHECK(hi <= 65579);
                        CHECK(hi < static_cast<int64_t>(bytes.size()));
                    }
                } else {
                    CHECK(false);
                }
            }
        }

        // Astra2033 H6: incremental uncued discovery traverses intervening Void metadata with originating
        // ownership, and pending decoder discovery survives a loader running ahead.
        {
            auto a = make_cl(0, audio_n(2));
            auto c = make_cl(40, audio_n(2));
            auto v = el(eb::kVoid, std::vector<uint8_t>(25, 0));
            auto b = simple_file(cat({a, v, c}), 80);
            const int start = static_cast<int>(b.size() - c.size());
            auto sh = std::make_shared<Shared>();
            Track t(9741, sh, static_cast<int64_t>(b.size()), 0, true);
            t.set_fetch_limit_ms(100);
            CHECK(t.feed(0, b.data(), static_cast<size_t>(start - static_cast<int>(v.size()))) == XC_OK);
            int64_t lo = 0, hi = 0;
            int requests = 0;
            for (int i = 0; i < 80; ++i) {
                t.decode_some(0, 10000, 25, nullptr);
                if (!t.next_fetch(100000, &lo, &hi)) break;
                CHECK(t.feed(lo, b.data() + lo, static_cast<size_t>(hi - lo)) == XC_OK);
                ++requests;
            }
            CHECK(requests > 0);
            play_n(t, 0, 50, 10);
            xc_track_info ti{};
            t.info(&ti);
            if (ti.error != 0 || ti.duration_samples != 3528 ||
                t.orig.first_missing(0, 3528) != 3528 ||
                t.orig.ready_run(0, 3528) != 3528) {
                std::printf("  astra2033 H6 void req=%d err=%d dur=%lld miss=%lld ready=%lld\n", requests,
                            (int)ti.error, (long long)ti.duration_samples,
                            (long long)t.orig.first_missing(0, 3528), (long long)t.orig.ready_run(0, 3528));
            }
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(ti.duration_samples == 3528);
            CHECK(t.orig.first_missing(0, 3528) == 3528);
            CHECK(t.orig.ready_run(0, 3528) == 3528);
        }
        for (int mode : {0, 1, 2}) {
            auto a = make_cl(0, audio_n(2));
            auto b = simple_file(cat({a, make_cl(40, audio_n(2)), make_cl(80, audio_n(2)),
                                      make_cl(120, audio_n(2)), make_cl(160, audio_n(2))}), 200);
            auto sh = std::make_shared<Shared>();
            Track t(9742, sh, static_cast<int64_t>(b.size()), 0, true);
            t.set_fetch_limit_ms(100);
            const int first = static_cast<int>(b.size() - a.size() * 4);
            CHECK(t.feed(0, b.data(), static_cast<size_t>(first)) == XC_OK);
            if (mode != 0) t.decode_some(0, 4800, 25, nullptr);
            int64_t lo = 0, hi = 0;
            int requests = 0;
            for (int i = 0; i < 80; ++i) {
                if (mode == 2) t.decode_some(0, 4800, 25, nullptr);
                if (!t.next_fetch(1024, &lo, &hi)) break;
                CHECK(t.feed(lo, b.data() + lo, static_cast<size_t>(hi - lo)) == XC_OK);
                ++requests;
            }
            CHECK(requests > 0);
            int work = 0;
            for (int i = 0; i < 10; ++i) work += t.decode_some(0, 4800, 25, nullptr) ? 1 : 0;
            xc_track_info ti{};
            t.info(&ti);
            if (ti.error != 0 || t.orig.first_missing(0, 4800) != 4800 ||
                t.orig.ready_run(0, 4800) != 4800) {
                std::printf("  astra2033 H6 loader mode=%d req=%d work=%d err=%d miss=%lld ready=%lld\n",
                            mode, requests, work, (int)ti.error,
                            (long long)t.orig.first_missing(0, 4800),
                            (long long)t.orig.ready_run(0, 4800));
            }
            CHECK(ti.error == 0 && !t.has_error());
            CHECK(t.orig.first_missing(0, 4800) == 4800);
            CHECK(t.orig.ready_run(0, 4800) == 4800);
        }

        // Astra2033 H7: stale worker snapshot invalidation between Opus consumption and PCM publication.
        {
            auto b = simple_file(make_cl(0, audio_n(8)), 160);
            auto sh = std::make_shared<Shared>();
            Track t(9743, sh, static_cast<int64_t>(b.size()), 0, true);
            CHECK(t.feed(0, b.data(), b.size()) == XC_OK);
            t.set_role_position_and_bump(kRoleNext, 0);
            DecodeSnapshot snap = t.op_snapshot();
            snap.from = 0;
            snap.to = 7680;
            track_test_reset_aac_observability();
            track_test_invalidate_after_decoded_aus(1);
            const bool worked = t.decode_some_snapshot(snap, 25, nullptr);
            track_test_invalidate_after_decoded_aus(0);
            xc_track_info ti{};
            t.info(&ti);
            CHECK(!t.op_matches(snap));
            CHECK(!worked);
            CHECK(ti.error == 0);
            CHECK(t.orig.first_missing(0, 7368) == 0);  // stale worker published nothing
            CHECK(track_test_stale_pcm_rejects() >= 1);  // deterministic stale rejection path ran
            // The invalidated cursor must replay cleanly from a fresh snapshot.
            t.set_role_position_and_bump(kRoleCurrent, 0);
            DecodeSnapshot fresh = t.op_snapshot();
            fresh.from = 0;
            fresh.to = 7680;
            bool done = false;
            for (int i = 0; i < 20; ++i) {
                if (t.orig.first_missing(0, 7368) == 7368) {
                    done = true;
                    break;
                }
                t.decode_some_snapshot(fresh, 25, nullptr);
            }
            t.info(&ti);
            CHECK(done);
            CHECK(ti.error == 0);
            CHECK(t.orig.first_missing(0, 7368) == 7368);
        }

        // Astra2033 M1: shared WebM retention must behave identically for evict() and snapshot-validated
        // worker eviction (tied provisional starts and page-aligned final 41-byte cluster retained).
        {
            auto cp4 = [&](int time, int pos) {
                return el(eb::kCuePoint,
                          cat({uint_el(eb::kCueTime, static_cast<uint64_t>(time), 4),
                               el(eb::kCueTrackPositions,
                                  cat({uint_el(0xF7, 1, 1), uint_el(eb::kCueClusterPosition, pos, 4)}))}));
            };
            auto info = info_el(1000000, 300020.0f);
            auto tr = tracks_el();
            const std::vector<uint8_t> pkt10 = {0xF0, 0, 0};
            std::vector<std::vector<uint8_t>> clusters;
            std::vector<int> times;
            for (int i = 0; i < 15; ++i) {
                std::vector<uint8_t> body = uint_el(eb::kTimecode, static_cast<uint64_t>(20000 * i), 4);
                for (int j = 0; j < 20; ++j) {
                    std::vector<uint8_t> blk = {0x81, static_cast<uint8_t>((j * 1000) >> 8),
                                                static_cast<uint8_t>((j * 1000) & 0xFF),
                                                static_cast<uint8_t>(0x80 | (2 << 1)), 49};
                    for (int k = 0; k < 50; ++k) blk.insert(blk.end(), {0xF8, 0, 0});
                    auto bg = el(eb::kBlockGroup,
                                 cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, 0, 8)}));
                    body.insert(body.end(), bg.begin(), bg.end());
                }
                clusters.push_back(el(eb::kCluster, body));
                times.push_back(20000 * i);
            }
            for (int tm : {300000, 300010}) {
                clusters.push_back(el(eb::kCluster,
                                      cat({uint_el(eb::kTimecode, static_cast<uint64_t>(tm), 4), block_el(0, pkt10)})));
                times.push_back(tm);
            }
            auto cues = [&](int base) {
                std::vector<uint8_t> body;
                for (size_t i = 0; i < clusters.size(); ++i) {
                    auto cp = cp4(times[i], base);
                    body.insert(body.end(), cp.begin(), cp.end());
                    base += static_cast<int>(clusters[i].size());
                }
                return el(eb::kCues, body);
            };
            auto make = [&](int n) {
                std::vector<uint8_t> pad = el(eb::kVoid, std::vector<uint8_t>(static_cast<size_t>(n), 0));
                std::vector<uint8_t> body =
                    cat({info, tr, cues(static_cast<int>(info.size() + tr.size() + cues(0).size() + pad.size())),
                         pad});
                for (const auto& c : clusters) body.insert(body.end(), c.begin(), c.end());
                return webm_file(body);
            };
            const int off = 2 * ByteStore::kPage;
            auto bytes = make(off - static_cast<int>(make(0).size()) + static_cast<int>(clusters.back().size()));
            for (int snapmode : {0, 1}) {
                auto sh = std::make_shared<Shared>();
                Track t(9744, sh, 49ll * 1024 * 1024, 0, false);
                CHECK(t.feed(0, bytes.data(), static_cast<size_t>(off)) == XC_OK);
                t.set_role_position_and_bump(kRoleCurrent, 0);
                DecodeSnapshot snap = t.op_snapshot();
                snap.from = 0;
                snap.to = 60 * 48000;
                int fetched = 0;
                int64_t lo = 0, hi = 0;
                for (int i = 0; i < 64; ++i) {
                    t.decode_some_snapshot(snap, 50, nullptr);
                    if (!t.next_fetch(64, &lo, &hi)) break;
                    CHECK(lo >= 0 && hi > lo && hi <= static_cast<int64_t>(bytes.size()));
                    CHECK(t.feed(lo, bytes.data() + lo, static_cast<size_t>(hi - lo)) == XC_OK);
                    ++fetched;
                    if (snapmode) t.evict_if_snapshot(0, snap);
                    else t.evict(0);
                }
                std::vector<uint8_t> cp(clusters.back().size());
                const size_t retained = t.read_bytes(off, cp.data(), cp.size());
                if (fetched != 1 || retained != cp.size() || t.has_error()) {
                    std::printf("  astra2033 M1 snap=%d fetched=%d retained=%zu/%zu err=%d\n", snapmode,
                                fetched, retained, cp.size(), t.has_error() ? 1 : 0);
                }
                CHECK(!t.has_error());
                CHECK(fetched == 1);
                CHECK(retained == cp.size());
            }
        }
    }
}

static void test_w3a_fix6_parser() {
    using namespace xc;
    using namespace testmedia;

    // Finding 2 (H4/M2): 50,000 one-sample runs in a single fragment must make forward progress under the
    // configured 1.5M work ceiling (the old preflight estimate blocked every fresh call forever).
    {
        AacFixture many = synthetic_fixture(48000, 2, 50000);
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.one_trun_per_sample = true;
        o.fragment_count = 1;
        o.trex_default_size = static_cast<uint32_t>(many.aus[0].size());
        auto bytes = build_mp4(many, o);
        ByteStore st(static_cast<int64_t>(bytes.size()));
        st.write(0, bytes.data(), bytes.size());
        mp4_test_set_work_ceiling(1500000);
        mp4_test_reset_counters();
        Mp4Index idx;
        Need n;
        CHECK(idx.parse(st, n) == ReadResult::Ready);
        bool hole = true;
        ReadResult r = drive_mp4(st, bytes, [&](Need& nn) { return idx.validate_all(st, nn); }, 20000, 0,
                                 nullptr, &hole);
        if (r != ReadResult::Ready) {
            std::printf("  fix6 50k-trun validate r=%d err=%s yields=%llu\n", (int)r, idx.last_error().c_str(),
                        (unsigned long long)mp4_test_work_yield_count());
        }
        CHECK(r == ReadResult::Ready && hole);
        CHECK(mp4_test_peak_call_work_ops() <= 1500000);
        CHECK(mp4_test_peak_call_work_ops() > 0);
        CHECK(idx.retained_index_bytes_for_test() <= (16ll << 20));
        mp4_test_set_work_ceiling(0);
    }

    // Finding 1/2 (H4/M2): 3,000 fragments of 100 AUs plus one 600,000-AU fragment with legal padding
    // bringing the logical box count close to 65,536. Full and sparse feed must complete without a false
    // box cap or Yield-invalidated retry, with peak work <= ceiling and empty Need on every Yield.
    {
        AacFixture big;
        big.rate = 48000;
        big.channels = 2;
        big.asc = lc_asc(48000, 2);
        const std::vector<uint8_t> au = silent_lc_stereo_au();
        big.aus.assign(900000, au);
        big.total_decode_frames = 900000LL * 1024;
        big.presentation_frames = big.total_decode_frames;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts.assign(3000, 100);
        o.frag_counts.push_back(600000);
        o.leading_free_boxes = 44400;
        auto bytes = build_mp4(big, o);
        auto mdats = top_level_boxes(bytes, "mdat");
        CHECK(mdats.size() == 3001);
        const int64_t last_au_off = static_cast<int64_t>(bytes.size()) - static_cast<int64_t>(au.size());
        const int64_t last_tick = 899999LL * 1024;
        for (int sparse = 0; sparse < 2; ++sparse) {
            const uint64_t ceiling = sparse ? 1500000u : mp4_test_default_work_ceiling();
            mp4_test_set_index_budget(16ll << 20);
            mp4_test_set_work_ceiling(sparse ? 1500000u : 0u);
            mp4_test_reset_counters();
            ByteStore st(static_cast<int64_t>(bytes.size()));
            if (!sparse) st.write(0, bytes.data(), bytes.size());
            Mp4Index idx;
            bool hole = true;
            ReadResult r = drive_mp4(st, bytes, [&](Need& nn) { return idx.parse(st, nn); }, 400000, 0, nullptr,
                                     &hole);
            if (r != ReadResult::Ready) {
                std::printf("  fix6 near-cap parse sparse=%d r=%d err=%s\n", sparse, (int)r,
                            idx.last_error().c_str());
            }
            CHECK(r == ReadResult::Ready && hole);
            CHECK(idx.retained_index_bytes_for_test() <= (16ll << 20));
            mp4_test_reset_counters();
            r = drive_mp4(st, bytes, [&](Need& nn) { return idx.validate_all(st, nn); }, 400000, 0, nullptr,
                          &hole);
            if (r != ReadResult::Ready) {
                std::printf("  fix6 near-cap validate sparse=%d r=%d err=%s boxes=%lld yields=%llu\n", sparse,
                            (int)r, idx.last_error().c_str(), (long long)mp4_test_box_count(),
                            (unsigned long long)mp4_test_work_yield_count());
            }
            CHECK(r == ReadResult::Ready && hole);
            const int64_t boxes = mp4_test_box_count();
            CHECK(boxes > 65000 && boxes < 65536);
            CHECK(mp4_test_work_yield_count() > 0);
            CHECK(mp4_test_peak_call_work_ops() <= ceiling);
            CHECK(mp4_test_total_work_ops() >= mp4_test_peak_call_work_ops());
            CHECK(idx.retained_index_bytes_for_test() <= (16ll << 20));
            AccessUnit last_au;
            r = drive_mp4(st, bytes,
                          [&](Need& nn) { return idx.locate_media_tick(st, last_tick, last_au, nn); }, 400000, 0,
                          nullptr, &hole);
            if (r != ReadResult::Ready) {
                std::printf("  fix6 near-cap locate sparse=%d r=%d err=%s\n", sparse, (int)r,
                            idx.last_error().c_str());
            }
            CHECK(r == ReadResult::Ready && hole);
            if (last_au.offset != last_au_off) {
                std::printf("  fix6 near-cap last offset sparse=%d got=%lld want=%lld size=%zu\n", sparse,
                            (long long)last_au.offset, (long long)last_au_off, bytes.size());
            }
            CHECK(last_au.offset == last_au_off);
            CHECK(idx.retained_index_bytes_for_test() <= (16ll << 20));
        }
        mp4_test_set_work_ceiling(0);
        mp4_test_set_index_budget(16ll << 20);
    }

    // Finding 3 (M3/H2): two 500,000-AU multi-mdat fragments with pending allocations charged against the
    // shared 16 MiB budget across NeedBytes/Yield, and transferred exactly once across
    // insert/suspension/reload. Actual charged retained capacity never exceeds the budget.
    {
        AacFixture big;
        big.rate = 48000;
        big.channels = 2;
        big.asc = lc_asc(48000, 2);
        const std::vector<uint8_t> au_bytes = silent_lc_stereo_au();
        big.aus.assign(1000000, au_bytes);
        big.total_decode_frames = 1000000LL * 1024;
        big.presentation_frames = big.total_decode_frames;
        Mp4Options o;
        o.fragmented = true;
        o.with_sidx = false;
        o.use_elst = false;
        o.frag_counts = {500000, 500000};
        o.multi_mdat = true;
        o.multi_mdat_gap = 13;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(big, o, &ranges);
        CHECK(ranges.size() == 1000000);
        const int64_t budget = 16ll << 20;
        mp4_test_set_index_budget(budget);
        mp4_test_set_work_ceiling(1500000);
        mp4_test_reset_counters();
        ByteStore st(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        bool saw_pending_suspend = false;
        bool saw_yield = false;
        auto run_budgeted = [&](auto&& op, AccessUnit& out) -> ReadResult {
            Need n;
            for (int steps = 0; steps < 400000; ++steps) {
                n = Need{};
                ReadResult r = op(n, out);
                CHECK(idx.retained_index_bytes_for_test() <= budget);
                if (r == ReadResult::Yield) {
                    CHECK(!n.valid());
                    saw_yield = true;
                    continue;
                }
                if (r == ReadResult::Ready) return r;
                if (r == ReadResult::NeedBytes) {
                    if (idx.retained_index_bytes_for_test() >= 11ll * 1024 * 1024) saw_pending_suspend = true;
                    if (!n.valid() || n.from < 0 || n.to > static_cast<int64_t>(bytes.size())) return ReadResult::Invalid;
                    if (st.has(n.from, n.to)) return ReadResult::Invalid;
                    fill_bytes(st, bytes, n.from, n.to);
                    continue;
                }
                return r;
            }
            return ReadResult::Invalid;
        };
        AccessUnit out_au;
        ReadResult r = run_budgeted(
            [&](Need& n, AccessUnit& o2) { return idx.locate_media_tick(st, 750000LL * 1024, o2, n); }, out_au);
        if (r != ReadResult::Ready) {
            std::printf("  fix6 pending-budget locate r=%d err=%s\n", (int)r, idx.last_error().c_str());
        }
        CHECK(r == ReadResult::Ready);
        CHECK(out_au.offset == ranges[750000].first);
        CHECK(saw_pending_suspend);
        CHECK(mp4_test_peak_call_work_ops() <= 1500000);
        CHECK(idx.retained_index_bytes_for_test() <= budget);
        // Reload fragments across the shared budget in both directions.
        AccessUnit a1, a2;
        r = run_budgeted(
            [&](Need& n, AccessUnit& o2) { return idx.locate_media_tick(st, 250000LL * 1024, o2, n); }, a1);
        CHECK(r == ReadResult::Ready && a1.offset == ranges[250000].first);
        r = run_budgeted(
            [&](Need& n, AccessUnit& o2) { return idx.locate_media_tick(st, 750000LL * 1024, o2, n); }, a2);
        CHECK(r == ReadResult::Ready && a2.offset == ranges[750000].first);
        CHECK(mp4_test_peak_call_work_ops() <= 1500000);
        CHECK(idx.retained_index_bytes_for_test() <= budget);
        // A full-store locate spans both 500k-AU fragments in one public call; the configured ceiling
        // yields with the second fragment's completed/pending sample charge still inside the shared budget.
        {
            ByteStore full(static_cast<int64_t>(bytes.size()));
            full.write(0, bytes.data(), bytes.size());
            mp4_test_set_index_budget(budget);
            mp4_test_set_work_ceiling(1500000);
            mp4_test_reset_counters();
            Mp4Index fidx;
            Need fn;
            CHECK(fidx.parse(full, fn) == ReadResult::Ready);
            bool fyield = false;
            bool f_pending = false;
            AccessUnit fa;
            for (int steps = 0; steps < 200; ++steps) {
                Need n2{};
                ReadResult rr = fidx.locate_media_tick(full, 750000LL * 1024, fa, n2);
                CHECK(fidx.retained_index_bytes_for_test() <= budget);
                if (rr == ReadResult::Yield) {
                    CHECK(!n2.valid());
                    fyield = true;
                    if (fidx.retained_index_bytes_for_test() >= 11ll * 1024 * 1024) f_pending = true;
                    continue;
                }
                if (rr == ReadResult::Ready) {
                    CHECK(fa.offset == ranges[750000].first);
                    break;
                }
                CHECK(false);
                break;
            }
            CHECK(fyield);
            CHECK(f_pending);
            CHECK(mp4_test_peak_call_work_ops() <= 1500000);
        }
        // validate_all also keeps pending allocations inside the shared budget across sparse fills/yields.
        r = run_budgeted([&](Need& n, AccessUnit&) { return idx.validate_all(st, n); }, a1);
        if (r != ReadResult::Ready) {
            std::printf("  fix6 pending-budget validate r=%d err=%s\n", (int)r, idx.last_error().c_str());
        }
        CHECK(r == ReadResult::Ready);
        CHECK(idx.retained_index_bytes_for_test() <= budget);
        mp4_test_set_work_ceiling(0);
        mp4_test_set_index_budget(16ll << 20);
    }
}

static void test_mf_lifecycle_50() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    using namespace testmedia;
    uint32_t m0 = xc_decoder_mask();
    const bool lc = (m0 & static_cast<uint32_t>(kDecoderMp4Lc)) != 0;
    std::printf("  decoder mask 0x%x (LC %s)\n", m0, lc ? "present" : "unavailable");
    CHECK((m0 & static_cast<uint32_t>(kDecoderWebmOpus)) != 0);
    CHECK((m0 & static_cast<uint32_t>(kDecoderMp4He)) == 0);
    if (!lc) {
        if (full_rig_required()) {
            std::printf("FAIL 50-engine AAC lifecycle gate (required full-rig MF LC unavailable)\n");
            CHECK(false);
        }
        skip_suite("50-engine AAC lifecycle gate (MF LC unavailable)");
        return;
    }
    const AacFixture f = synthetic_fixture(48000, 2, 6);
    auto mp4 = build_mp4(f, Mp4Options{});
    const int64_t expected_end = fixture_frames48(f);
    int verified = 0;
    int rapid = 0;
    for (int i = 0; i < 50; ++i) {
        const bool cancel_early = (i % 7 == 6);
        {
            xc_engine* e = xc_engine_create(48000, 0);
            CHECK(e != nullptr);
            if (!e) continue;
            xc_track* t = xc_track_create(e, static_cast<int64_t>(mp4.size()), 0);
            CHECK(t != nullptr);
            if (t) {
                CHECK(xc_track_feed(t, 0, mp4.data(), mp4.size()) == XC_OK);
                CHECK(xc_engine_set_track(e, t, 0) == XC_OK);
                if (cancel_early) {
                    ++rapid;
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                } else {
                    bool done = false;
                    for (int k = 0; k < 1000; ++k) {
                        xc_track_info ti{};
                        xc_track_info_get(t, &ti);
                        if (ti.error != 0) break;
                        if (ti.duration_samples == expected_end && ti.decoded_until >= expected_end) {
                            done = true;
                            break;
                        }
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                    xc_track_info ti{};
                    xc_track_info_get(t, &ti);
                    if (!done) {
                        std::printf("  lifecycle round %d decode incomplete dur=%lld expected=%lld decoded=%lld err=%d\n",
                                    i, (long long)ti.duration_samples, (long long)expected_end,
                                    (long long)ti.decoded_until, (int)ti.error);
                    }
                    CHECK(done && ti.error == 0 && ti.duration_samples == expected_end);
                    if (done) ++verified;
                }
            }
            xc_engine_destroy(e);
            if (t) {
                xc_track_info late{};
                xc_track_info_get(t, &late);
                xc_track_release(t);
            }
        }
        CHECK(aac_test_com_count() == 0);
        CHECK(aac_test_lease_count() == 0);
        CHECK(aac_test_mf_module_loaded() == 0);
        CHECK(aac_test_active_transforms() == 0);
        CHECK(aac_test_active_samples() == 0);
        CHECK(aac_test_active_buffers() == 0);
        if (i % 10 == 9) {
            uint32_t m = xc_decoder_mask();
            CHECK((m & static_cast<uint32_t>(kDecoderWebmOpus)) != 0);
            CHECK((m & static_cast<uint32_t>(kDecoderMp4Lc)) != 0);
        }
    }
    CHECK(verified == 50 - rapid && verified >= 43);
    for (int k = 0; k < 5; ++k) {
        xc_engine* e1 = xc_engine_create(48000, 0);
        xc_engine* e2 = xc_engine_create(48000, 0);
        CHECK(e1 && e2);
        if (!e1 || !e2) {
            if (e1) xc_engine_destroy(e1);
            if (e2) xc_engine_destroy(e2);
            continue;
        }
        xc_track* t1 = xc_track_create(e1, static_cast<int64_t>(mp4.size()), 0);
        xc_track* t2 = xc_track_create(e2, static_cast<int64_t>(mp4.size()), 0);
        CHECK(t1 && t2);
        if (t1 && t2) {
            CHECK(xc_track_feed(t1, 0, mp4.data(), mp4.size()) == XC_OK);
            CHECK(xc_track_feed(t2, 0, mp4.data(), mp4.size()) == XC_OK);
            CHECK(xc_engine_set_track(e1, t1, 0) == XC_OK);
            CHECK(xc_engine_set_track(e2, t2, 0) == XC_OK);
            bool d1 = false, d2 = false;
            for (int w = 0; w < 1000 && !(d1 && d2); ++w) {
                xc_track_info i1{}, i2{};
                xc_track_info_get(t1, &i1);
                xc_track_info_get(t2, &i2);
                d1 = i1.error == 0 && i1.duration_samples == expected_end && i1.decoded_until >= expected_end;
                d2 = i2.error == 0 && i2.duration_samples == expected_end && i2.decoded_until >= expected_end;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(d1 && d2);
        }
        xc_engine_destroy(e1);
        xc_engine_destroy(e2);
        if (t1) xc_track_release(t1);
        if (t2) xc_track_release(t2);
        CHECK(aac_test_com_count() == 0);
        CHECK(aac_test_lease_count() == 0);
        CHECK(aac_test_mf_module_loaded() == 0);
        CHECK(aac_test_active_transforms() == 0);
        CHECK(aac_test_active_samples() == 0);
        CHECK(aac_test_active_buffers() == 0);
    }
    {
        std::atomic<int> ok{0};
        std::vector<std::thread> ths;
        for (int i = 0; i < 4; ++i) {
            ths.emplace_back([&] {
                uint32_t m = xc_decoder_mask();
                if ((m & static_cast<uint32_t>(kDecoderWebmOpus)) && (m & static_cast<uint32_t>(kDecoderMp4Lc))) ++ok;
            });
        }
        for (auto& th : ths) th.join();
        CHECK(ok.load() == 4);
    }
    CHECK(aac_test_com_count() == 0);
    CHECK(aac_test_lease_count() == 0);
    CHECK(aac_test_mf_module_loaded() == 0);
    CHECK(aac_test_active_transforms() == 0);
    CHECK(aac_test_active_samples() == 0);
    CHECK(aac_test_active_buffers() == 0);
#else
    (void)0;
#endif
}

// W3-G fix5: synchronized callback-idle validation in Retirer (concurrent start/eviction/collection).
static void test_pcm_reclaim_callback_sync() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    auto sh = std::make_shared<Shared>();
    std::atomic<int> freed{0};
    PcmStore p;
    p.init(48000 * 4);
    std::vector<int16_t> pcm(48000 * 2 * 2, 7);
    CHECK(p.write(0, pcm.data(), 48000));
    CHECK(p.write(48000 * 2, pcm.data(), 48000));
    sh->retirer.retire([&] { freed.fetch_add(1, std::memory_order_relaxed); }, 0);

    retirer_test_collect_gate_arm(true);
    std::thread collector([&] { sh->retirer.collect(&sh->gen); });
    CHECK(retirer_test_collect_gate_wait_entered(3000));
    // Playback starts (callback becomes active) while the collector has not sampled idle yet.
    sh->retirer.set_callback_idle(false);
    sh->callback_idle.store(false, std::memory_order_release);
    // Concurrent eviction retires more pages while the collector is paused and playback is active.
    sh->retirer.retire([&] { freed.fetch_add(1, std::memory_order_relaxed); }, 0);
    p.evict_outside(48000 * 2, 48000 * 3, &sh->retirer, &sh->gen);
    retirer_test_collect_gate_release();
    collector.join();
    retirer_test_collect_gate_arm(false);
    CHECK(freed.load() == 0);
    // One callback generation is not enough: two-generation grace still applies.
    sh->gen.fetch_add(1, std::memory_order_release);
    sh->retirer.collect(&sh->gen);
    CHECK(freed.load() == 0);
    sh->gen.fetch_add(1, std::memory_order_release);
    sh->retirer.collect(&sh->gen);
    CHECK(freed.load() == 2);
    // An explicit idle hint cannot override an actively running callback.
    sh->retirer.retire([&] { freed.fetch_add(1, std::memory_order_relaxed); }, sh->gen.load());
    sh->retirer.collect(sh->gen.load(), true);
    CHECK(freed.load() == 2);
    sh->retirer.set_callback_idle(true);
    sh->retirer.collect(&sh->gen);
    CHECK(freed.load() == 3);
    sh->retirer.collect(~0ull, true);
#endif
}

// W3-G fix5: cancellation derives from the packed op state; deliberately reordered writers cannot regress it.
static void test_track_cancel_generation_reorder() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    auto sh = std::make_shared<Shared>();
    Track t(601, sh, 4096, 0);
    t.set_role_and_bump(kRoleCurrent);
    DecodeSnapshot first = t.op_snapshot();
    LocalReader reader;
    t.test_bind_reader_work(reader, first);
    CHECK(!reader.cancelled());

    track_op_commit_test_arm(true);
    std::thread slow_writer([&] { t.set_role_and_bump(kRoleCurrent); });
    CHECK(track_op_commit_test_wait_entered(3000));
    // Second writer commits while the first writer is paused after its CAS commit.
    t.bump_op_generation();
    track_op_commit_test_release();
    slow_writer.join();
    track_op_commit_test_arm(false);

    const uint64_t final_gen = t.op_generation();
    CHECK(final_gen == first.gen + 2);
    DecodeSnapshot final_snap = t.op_snapshot();
    CHECK(final_snap.gen == final_gen && final_snap.role == kRoleCurrent);
    t.test_bind_reader_work(reader, final_snap);
    CHECK(!reader.cancelled());  // old separate mirror could have regressed to final_gen-1 here
    t.test_bind_reader_work(reader, first);
    CHECK(reader.cancelled());
    CHECK(t.op_reserve_snapshot(final_snap));
    CHECK(!t.op_reserve_snapshot(first));
    sh->retirer.collect(~0ull, true);
#endif
}

// W3-G fix5: running-device seek command queue with a controlled render barrier after command processing.
static void test_running_seek_render_barrier() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    const int64_t frames = 48000 * 8;
    std::vector<int16_t> pcm(static_cast<size_t>(frames) * 2, 0);
    fill_tone_pcm(pcm, frames, 440.0, 8000.0, 48000);
    Engine e(48000, 0);
    e.test_set_auto_housekeeping(false);
    e.test_set_fake_device(true);
    auto t = make_pcm_track(e, pcm, frames);
    // Pause the current decoder worker at its pass gate so no stale/index snapshot is taken during the setup.
    e.test_worker_gate_arm(true);
    CHECK(e.set_track(t, 0) == XC_OK);
    CHECK(e.test_wait_worker_gate_entered(3000));
    CHECK(e.play(0) == XC_OK);
    std::vector<float> out(2 * 960, 0.f);
    e.render(out.data(), 960);
    const uint64_t gen_play = t->op_generation();
    CHECK(gen_play != 0);

    e.test_mixer_after_commands_arm(true);
    std::thread renderer([&] { e.render(out.data(), 960); });
    CHECK(e.test_wait_mixer_after_commands_entered(3000));
    // The render thread is past command processing with cb_.cursor at the old position. Control queues a seek.
    const int64_t target = 4 * 48000;
    CHECK(e.seek(target) == XC_OK);
    const uint64_t gen_after_seek = t->op_generation();
    CHECK(gen_after_seek > gen_play);
    CHECK(t->op_snapshot().playhead == target);
    e.test_mixer_after_commands_release();
    renderer.join();
    e.test_mixer_after_commands_arm(false);
    // The older render must not overwrite the pending seek position or publish progress under the old state.
    CHECK(t->op_snapshot().playhead == target);
    CHECK(t->op_generation() == gen_after_seek);

    // Let the decoder worker take its snapshot before the queued seek is applied to the callback state.
    const uint64_t seq_before = e.test_current_snapshot_seq();
    e.test_worker_gate_arm(false);
    e.test_worker_gate_release();
    bool snapshot_ok = false;
    for (int i = 0; i < 3000; ++i) {
        if (e.test_current_snapshot_seq() != seq_before) {
            snapshot_ok = e.test_current_snapshot_gen() == gen_after_seek &&
                          e.test_current_snapshot_from() == target;
            if (snapshot_ok) break;
            // A later snapshot may arrive; keep checking until timeout for the matching one.
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    CHECK(snapshot_ok);

    // Applying the queued seek bumps the generation again, invalidating obsolete decode work, and sets cursor.
    const uint64_t gen_before_apply = t->op_generation();
    e.render(out.data(), 960);
    CHECK(t->op_generation() > gen_before_apply);
    CHECK(t->op_snapshot().playhead == target);
    // Progress publication resumes on a clean render; account for bounded CAS retry by allowing a few
    // subsequent callbacks rather than assuming a single immediate progress commit.
    bool progressed = false;
    for (int i = 0; i < 16 && !progressed; ++i) {
        e.render(out.data(), 960);
        if (t->op_snapshot().playhead > target) progressed = true;
    }
    CHECK(progressed);
    e.stop();
    e.set_track(nullptr, 0);
    e.test_set_fake_device(false);
#endif
}

// W3-G fix5 follow-up: seek invalidation of a paused next-slot eviction is acknowledged through the specific
// eviction-completion gate before detaching next or allowing the next worker pass to run.
static void test_next_eviction_completion_gate() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    Engine e(48000, 0);
    e.test_set_auto_housekeeping(false);
    std::vector<int16_t> cur_pcm(4800 * 2, 0);
    fill_tone_pcm(cur_pcm, 4800, 300.0, 8000.0, 48000);
    auto cur = make_pcm_track(e, cur_pcm, 4800);
    auto nxt = std::make_shared<Track>(e.next_track_id(), e.shared(), std::wstring(L"nonexistent-evict.wav"), 100, 0);
    for (int i = 0; i < 5000 && !nxt->has_error() && !nxt->ready.load(); ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    const int64_t cap = 20 * 48000;
    const int64_t marker_off = 16 * 48000;
    nxt->orig.init(cap);
    nxt->orig.set_end(cap);
    nxt->end_samples.store(cap, std::memory_order_release);
    std::vector<int16_t> marker(960 * 2, 1234);
    CHECK(nxt->orig.write(marker_off, marker.data(), 960));
    nxt->ready.store(true, std::memory_order_release);

    CHECK(e.set_track(cur, 0) == XC_OK);
    local_test::decode_evict_gate_arm(true, kRoleNext);
    CHECK(e.set_next(nxt) == XC_OK);
    CHECK(local_test::decode_evict_gate_wait_entered(5000));
    const uint64_t gen_before = nxt->op_generation();
    CHECK(e.seek(0) == XC_OK);
    CHECK(nxt->op_role() == kRoleNext);
    CHECK(nxt->op_generation() != gen_before);
    local_test::decode_evict_done_arm(true);
    local_test::decode_evict_gate_release();
    local_test::decode_evict_gate_arm(false, kRoleNext);
    CHECK(local_test::decode_evict_done_wait_entered(3000));
    CHECK(nxt->op_role() == kRoleNext);
    CHECK(nxt->orig.first_missing(marker_off, marker_off + 960) == marker_off + 960);
    const uint64_t passes_before = e.test_next_passes();
    CHECK(e.set_next(nullptr) == XC_OK);
    CHECK(nxt->op_role() == kRoleNone);
    local_test::decode_evict_done_release();
    local_test::decode_evict_done_arm(false);
    CHECK(e.test_wait_next_passes(passes_before + 1, 3000));
    CHECK(nxt->orig.first_missing(marker_off, marker_off + 960) == marker_off + 960);
    local_test::decode_evict_gate_release();
    local_test::decode_evict_gate_arm(false, kRoleNext);
    local_test::decode_evict_done_release();
    local_test::decode_evict_done_arm(false);
    e.stop();
    e.set_track(nullptr, 0);
    e.set_next(nullptr);
#endif
}

// W3-G fix5: sparse WebM worker snapshot validation across promotion, distant seek and delayed eviction.
static void test_sparse_next_eviction_snapshot() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    std::vector<uint8_t> webm = sparse_long_webm();
    CHECK(!webm.empty());
    Engine e(48000, 0);
    e.test_set_auto_housekeeping(false);
    const int64_t cur_frames = 4800;
    std::vector<int16_t> cur_pcm(static_cast<size_t>(cur_frames) * 2, 0);
    fill_tone_pcm(cur_pcm, cur_frames, 300.0, 8000.0, 48000);
    auto cur = make_pcm_track(e, cur_pcm, cur_frames);
    auto nxt = std::make_shared<Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(webm.size()), 0);
    CHECK(nxt->feed(0, webm.data(), webm.size()) == XC_OK);
    CHECK(nxt->ready.load());

    CHECK(e.set_next(nxt) == XC_OK);
    bool head_ready = false;
    for (int i = 0; i < 10000; ++i) {
        const int64_t end = nxt->end_samples.load(std::memory_order_acquire);
        const int64_t head = std::min<int64_t>(72000, end > 0 ? end : 72000);
        if (head > 0 && nxt->orig.first_missing(0, head) == head) {
            head_ready = true;
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    CHECK(head_ready);
    // Pause the next worker at its eviction commit after the head is decoded.
    local_test::decode_evict_gate_arm(true, kRoleNext);
    e.shared()->wake();
    CHECK(local_test::decode_evict_gate_wait_entered(5000));
    const int64_t target = 80 * 48000;
    // Drop any prefetched tail page outside the next-slot head window so the distant seek must refill it.
    nxt->orig.evict_outside(0, 2 * 48000, &e.shared()->retirer, &e.shared()->gen);
    CHECK(nxt->orig.first_missing(target, target + 4800) == target);
    // Play the short current track to completion -> gapless promotion of the long sparse track.
    CHECK(e.set_track(cur, 0) == XC_OK);
    CHECK(e.play(0) == XC_OK);
    std::vector<float> out(2 * 960, 0.f);
    xc_event ev{};
    bool promoted = false;
    for (int b = 0; b < 200 && !promoted; ++b) {
        e.render(out.data(), 960);
        while (e.poll_event(&ev)) {
            if (ev.type == XC_EV_TRACK_CHANGED && ev.track_id == nxt->id) promoted = true;
        }
    }
    CHECK(promoted);
    // Distant seek: the current worker refills PCM around 80 s while the stale next worker is still paused.
    CHECK(e.seek(target) == XC_OK);
    bool fresh = false;
    for (int i = 0; i < 5000; ++i) {
        if (nxt->orig.first_missing(target, target + 4800) == target + 4800) {
            fresh = true;
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    CHECK(fresh);
    CHECK(local_test::decode_evict_gate_entered());
    // Pause current decoding after establishing the fresh window: a stale eviction must not be allowed to
    // discard it and then mask the violation by letting the current worker refill before the assertion.
    local_test::decode_dispatch_gate_arm(true, kRoleCurrent);
    e.shared()->wake();
    CHECK(local_test::decode_dispatch_gate_wait_entered(5000));
    const uint64_t next_passes_before = e.test_next_passes();
    local_test::decode_evict_done_arm(true);
    local_test::decode_evict_gate_release();
    local_test::decode_evict_gate_arm(false, kRoleNext);
    CHECK(local_test::decode_evict_done_wait_entered(3000));
    // The delayed next-slot eviction snapshot is stale and must not discard the fresh current window; the
    // current worker is still paused so no refill can hide an erroneous eviction.
    CHECK(nxt->orig.first_missing(target, target + 4800) == target + 4800);
    local_test::decode_evict_done_release();
    local_test::decode_evict_done_arm(false);
    CHECK(e.test_wait_next_passes(next_passes_before + 1, 3000));
    CHECK(nxt->orig.first_missing(target, target + 4800) == target + 4800);
    xc_track_info ti{};
    nxt->info(&ti);
    CHECK(ti.error == 0);
    local_test::decode_dispatch_gate_release();
    local_test::decode_dispatch_gate_arm(false, kRoleCurrent);
    e.stop();
    e.set_track(nullptr, 0);
#endif
}

// Neon native final review: >48 MiB cued WebM sparse cold seek/eviction livelock and first-audible
// malformed leading-gap consistency.
static void test_neon_native_final() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    namespace eb = xc::ebml;
    const std::vector<uint8_t> head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 2, 0x38, 0x01,
                                       0x80, 0xBB, 0, 0, 0, 0, 0};
    auto info_el = [&](uint64_t scale, float dur_units) {
        uint32_t u = 0;
        std::memcpy(&u, &dur_units, 4);
        std::vector<uint8_t> db = {static_cast<uint8_t>(u >> 24), static_cast<uint8_t>(u >> 16),
                                   static_cast<uint8_t>(u >> 8), static_cast<uint8_t>(u)};
        return el(eb::kInfo, cat({uint_el(eb::kTimecodeScale, scale, 4), el(eb::kDuration, db)}));
    };
    auto tracks_el = [&]() {
        auto track = el(eb::kTrackEntry,
                        cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                             el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(eb::kCodecPrivate, head),
                             uint_el(eb::kCodecDelay, 6500000, 4)}));
        return el(eb::kTracks, track);
    };
    auto block_el = [&](int16_t rel, const std::vector<uint8_t>& p) {
        std::vector<uint8_t> b = {0x81, static_cast<uint8_t>(rel >> 8), static_cast<uint8_t>(rel & 0xFF), 0x80};
        b.insert(b.end(), p.begin(), p.end());
        return el(eb::kSimpleBlock, b);
    };
    auto cue_point4 = [&](uint32_t t_units, uint32_t pos) {
        return el(eb::kCuePoint,
                  cat({uint_el(eb::kCueTime, t_units, 4),
                       el(eb::kCueTrackPositions,
                          cat({uint_el(0xF7, 1, 1), uint_el(eb::kCueClusterPosition, pos, 4)}))}));
    };
    auto cluster4 = [&](uint32_t tc, const std::vector<uint8_t>& body) {
        return el(eb::kCluster, cat({uint_el(eb::kTimecode, tc, 4), body}));
    };
    const std::vector<uint8_t> pkt = {0xF8, 0, 0};
    auto audio_n = [&](int count, bool trim_first) {
        std::vector<uint8_t> body;
        for (int i = 0; i < count; ++i) {
            if (i == 0 && trim_first) {
                std::vector<uint8_t> blk = {0x81, 0, 0, 0x80};
                blk.insert(blk.end(), pkt.begin(), pkt.end());
                auto bg = el(eb::kBlockGroup,
                             cat({el(eb::kBlock, blk), uint_el(eb::kDiscardPadding, 500000ull, 8)}));
                body.insert(body.end(), bg.begin(), bg.end());
            } else {
                auto bl = block_el(static_cast<int16_t>(i * 20), pkt);
                body.insert(body.end(), bl.begin(), bl.end());
            }
        }
        return body;
    };

    // H1: >48 MiB cued WebM with trimmed Cluster 0 at <64 KiB, an intermediate cluster at >48 MiB and a
    // target cluster past it. Cold seek near the target must service Cluster 0 metadata first, survive
    // evict_if_snapshot without a fetch/evict livelock, publish the exact trimmed timeline and clear pins.
    {
        auto cl0 = cluster4(0, audio_n(8, true));
        auto cmid = cluster4(40000, audio_n(2, false));
        auto ctgt = cluster4(100000, audio_n(8, false));
        auto header_pad = el(eb::kVoid, std::vector<uint8_t>(8192, 0));
        auto info = info_el(1000000, 100320.0f);
        auto tr = tracks_el();
        const size_t ebml_sz = el(eb::kEBML, {}).size();
        const size_t seg_header_sz = 4 + 8;
        auto mk_cues = [&](uint64_t c0_rel, uint64_t cmid_rel, uint64_t ctgt_rel) {
            return el(eb::kCues, cat({cue_point4(0, static_cast<uint32_t>(c0_rel)),
                                      cue_point4(40000, static_cast<uint32_t>(cmid_rel)),
                                      cue_point4(100000, static_cast<uint32_t>(ctgt_rel))}));
        };
        auto cues0 = mk_cues(0, 0, 0);
        const uint64_t c0_rel = cues0.size() + info.size() + tr.size() + header_pad.size();
        const int64_t want_cmid_rel = (48ll * 1024 * 1024) + (128ll * 1024);
        const int64_t void_header = 1 + 8;
        const int64_t gap_body = want_cmid_rel - static_cast<int64_t>(c0_rel + cl0.size()) - void_header;
        CHECK(gap_body > 0);
        const uint64_t cmid_rel = c0_rel + cl0.size() + static_cast<uint64_t>(void_header + gap_body);
        const uint64_t ctgt_rel = cmid_rel + cmid.size();
        CHECK(cues0.size() == mk_cues(0, cmid_rel, ctgt_rel).size());
        auto cues = mk_cues(c0_rel, cmid_rel, ctgt_rel);
        const uint64_t seg_body_sz =
            cues.size() + info.size() + tr.size() + header_pad.size() + cl0.size() +
            static_cast<uint64_t>(void_header + gap_body) + cmid.size() + ctgt.size();
        std::vector<uint8_t> bytes;
        bytes.reserve(ebml_sz + seg_header_sz + seg_body_sz);
        auto append = [&](const std::vector<uint8_t>& v) {
            bytes.insert(bytes.end(), v.begin(), v.end());
        };
        append(el(eb::kEBML, {}));
        put_id(bytes, eb::kSegment);
        put_size8(bytes, seg_body_sz);
        append(cues);
        append(info);
        append(tr);
        append(header_pad);
        append(cl0);
        put_id(bytes, eb::kVoid);
        put_size8(bytes, static_cast<uint64_t>(gap_body));
        bytes.resize(bytes.size() + static_cast<size_t>(gap_body), 0);
        append(cmid);
        append(ctgt);
        CHECK(bytes.size() > 48ll * 1024 * 1024);
        const int64_t segment_data = static_cast<int64_t>(ebml_sz + seg_header_sz);
        const int64_t c0_off = segment_data + static_cast<int64_t>(c0_rel);
        const int64_t cmid_off = segment_data + static_cast<int64_t>(cmid_rel);
        const int64_t ctgt_off = segment_data + static_cast<int64_t>(ctgt_rel);
        CHECK(c0_off > 0 && c0_off < 64 * 1024);
        CHECK(cl0.size() < 64 * 1024);
        CHECK(cmid_off > 48ll * 1024 * 1024);
        CHECK(ctgt_off > cmid_off);
        const int64_t seek_pos = 4805000;  // inside the 100 s target cluster, beyond 48 MiB in bytes
        const int64_t exact_end = (100000ll * 48 - 312) + 8 * 960 - 24;
        auto sh = std::make_shared<Shared>();
        Track t(9800, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), static_cast<size_t>(c0_off + 12)) == XC_OK);
        t.set_role_position_and_bump(kRoleCurrent, seek_pos);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0);
        bool cluster0_fetched = false;
        int cluster0_fetches = 0;
        bool completed = false;
        int iterations = 0;
        for (; iterations < 256; ++iterations) {
            DecodeSnapshot snap = t.op_snapshot();
            snap.from = seek_pos;
            snap.to = seek_pos + 48000;
            t.decode_some_snapshot(snap, 25, nullptr);
            t.evict_if_snapshot(snap.from, snap);
            t.info(&ti);
            if (ti.error != 0) break;
            if (ti.duration_samples == exact_end &&
                t.orig.first_missing(4804800, exact_end) == exact_end) {
                completed = true;
                break;
            }
            int64_t lo = 0, hi = 0;
            if (!t.next_fetch(64 * 1024, &lo, &hi)) continue;
            CHECK(lo >= 0 && hi > lo && hi <= static_cast<int64_t>(bytes.size()));
            if (lo < c0_off + static_cast<int64_t>(cl0.size()) && hi > c0_off) {
                cluster0_fetched = true;
                ++cluster0_fetches;
            }
            CHECK(t.feed(lo, bytes.data() + lo, static_cast<size_t>(hi - lo)) == XC_OK);
        }
        if (!completed || ti.error != 0 || !cluster0_fetched) {
            std::printf("  neon H1 completed=%d err=%d iter=%d c0_fetched=%d fetches=%d dur=%lld miss=%lld\n",
                        completed ? 1 : 0, (int)ti.error, iterations, cluster0_fetched ? 1 : 0, cluster0_fetches,
                        (long long)ti.duration_samples, (long long)t.orig.first_missing(4804800, exact_end));
        }
        CHECK(completed);
        CHECK(iterations < 256);
        CHECK(ti.error == 0 && !t.has_error());
        CHECK(cluster0_fetched);
        CHECK(ti.duration_samples == exact_end);
        CHECK(t.orig.first_missing(4804800, exact_end) == exact_end);
        CHECK(t.orig.ready_run(4804800, exact_end - 4804800) == exact_end - 4804800);
        // After resolution the explicit scan pin must be cleared and must not displace/evict the active
        // target cluster bytes during eviction.
        CHECK(!t.test_webm_scan_need_active());
        DecodeSnapshot final_snap = t.op_snapshot();
        final_snap.from = seek_pos;
        final_snap.to = seek_pos + 48000;
        t.evict_if_snapshot(final_snap.from, final_snap);
        CHECK(!t.test_webm_scan_need_active());
        std::vector<uint8_t> ctgt_buf(ctgt.size());
        CHECK(t.read_bytes(ctgt_off, ctgt_buf.data(), ctgt_buf.size()) == ctgt_buf.size());
    }

    // Astra final H2: long uncued (>48 MiB, >300 s) stream with a withheld late successor header must
    // abandon the stale frontier discovery after a discontinuous backward seek and refill/play the
    // evicted beginning through the production snapshot decode/evict/fetch cycle without fetching the
    // out-of-window successor.
    {
        const int64_t kSec = 48000;
        const int64_t kFrontierSec = 301;
        const int64_t kClusterCount = kFrontierSec + 1;  // 0..301 s inclusive
        auto cluster_body = audio_n(50, false);          // 50 * 20 ms = 1 s per cluster
        // Place the first cluster beyond ByteStore's 256 KiB page 0 and a large internal Void after it so
        // frontier eviction drops the beginning's compressed pages long before cluster-for-sample(241 s).
        auto header_pad = el(eb::kVoid, std::vector<uint8_t>(300 * 1024, 0));
        auto internal_void = el(eb::kVoid, std::vector<uint8_t>(768 * 1024, 0));
        auto info = info_el(1000000, 400000.0f);
        auto tr = tracks_el();
        std::vector<uint8_t> content;
        auto append_to = [&](std::vector<uint8_t>& dst, const std::vector<uint8_t>& v) {
            dst.insert(dst.end(), v.begin(), v.end());
        };
        append_to(content, info);
        append_to(content, tr);
        append_to(content, header_pad);
        int64_t cfront_rel = -1;
        for (int64_t i = 0; i < kClusterCount; ++i) {
            if (i == 1) append_to(content, internal_void);
            if (i == kClusterCount - 1) cfront_rel = static_cast<int64_t>(content.size());
            auto cl = cluster4(static_cast<uint32_t>(i * 1000), cluster_body);
            append_to(content, cl);
        }
        CHECK(cfront_rel > 0);
        const size_t ebml_sz = el(eb::kEBML, {}).size();
        const size_t seg_header_sz = 4 + 8;
        const int64_t segment_data = static_cast<int64_t>(ebml_sz + seg_header_sz);
        const int64_t pre_void = segment_data + static_cast<int64_t>(content.size());
        const int64_t c0_off = segment_data + static_cast<int64_t>(info.size() + tr.size() + header_pad.size());
        const int64_t cfront_off = segment_data + cfront_rel;
        const int64_t prefix_end = pre_void;  // start of the withheld Void/successor header
        const int64_t target_total = (48ll << 20) + 4096;
        const int64_t void_header = 1 + 8;
        const int64_t gap_body = target_total - pre_void - void_header;
        CHECK(c0_off > 64 * 1024);
        CHECK(cfront_off > c0_off && cfront_off < prefix_end);
        CHECK(prefix_end - cfront_off < 2048);
        CHECK(gap_body > 0);
        const uint64_t seg_body_sz = content.size() + static_cast<uint64_t>(void_header + gap_body);
        std::vector<uint8_t> bytes;
        bytes.reserve(static_cast<size_t>(ebml_sz + seg_header_sz + seg_body_sz));
        append_to(bytes, el(eb::kEBML, {}));
        put_id(bytes, eb::kSegment);
        put_size8(bytes, seg_body_sz);
        append_to(bytes, content);
        put_id(bytes, eb::kVoid);
        put_size8(bytes, static_cast<uint64_t>(gap_body));
        bytes.resize(static_cast<size_t>(target_total), 0);
        CHECK(static_cast<int64_t>(bytes.size()) > (48ll << 20));
        CHECK(static_cast<int64_t>(bytes.size()) == pre_void + void_header + gap_body);
        auto sh = std::make_shared<Shared>();
        Track t(9902, sh, static_cast<int64_t>(bytes.size()), 0, false);
        t.set_role_position_and_bump(kRoleCurrent, 0);
        int64_t playhead = 0;
        bool frontier_pending = false;
        int forward_iters = 0;
        for (; forward_iters < 4000; ++forward_iters) {
            DecodeSnapshot snap = t.op_snapshot();
            snap.from = playhead;
            snap.to = playhead + kSec;
            t.decode_some_snapshot(snap, 25, nullptr);
            t.evict_if_snapshot(playhead, snap);
            if (t.test_webm_pending_discovery_active() && playhead == kFrontierSec * kSec) {
                frontier_pending = true;
                break;
            }
            int64_t lo = 0, hi = 0;
            if (t.next_fetch(64 * 1024, &lo, &hi)) {
                CHECK(lo >= 0 && hi > lo && hi <= static_cast<int64_t>(bytes.size()));
                if (lo < prefix_end) {
                    const int64_t feed_hi = std::min(hi, prefix_end);
                    CHECK(t.feed(lo, bytes.data() + lo, static_cast<size_t>(feed_hi - lo)) == XC_OK);
                }
            }
            if (t.orig.ready_run(playhead, kSec) == kSec && playhead < kFrontierSec * kSec) {
                playhead += kSec;
                t.set_role_position_and_bump(kRoleCurrent, playhead);
            }
        }
        xc_track_info ti{};
        t.info(&ti);
        if (!frontier_pending || ti.error != 0 || playhead != kFrontierSec * kSec) {
            std::printf("  final H2 frontier=%d err=%d playhead=%lld iters=%d pending=%d scan=%d\n",
                        frontier_pending ? 1 : 0, (int)ti.error, (long long)playhead, forward_iters,
                        t.test_webm_pending_discovery_active() ? 1 : 0, t.test_webm_scan_need_active() ? 1 : 0);
        }
        CHECK(frontier_pending);
        CHECK(forward_iters < 4000);
        CHECK(playhead == kFrontierSec * kSec);
        CHECK(ti.error == 0 && !t.has_error());
        CHECK(t.test_webm_pending_discovery_active());
        CHECK(t.test_webm_scan_need_active());
        CHECK(t.orig.first_missing(0, 960) < 960);  // beginning PCM was evicted at the 301 s frontier
        uint8_t cb0 = 0;
        CHECK(t.read_bytes(c0_off, &cb0, 1) == 0);  // beginning compressed bytes also evicted

        // Discontinuous backward seek to zero: the stale pending frontier discovery and structural scan
        // must be deferred/cleared, the beginning refetched and decoded, and the frontier successor never
        // requested from outside the new 300 s fetch window.
        t.set_role_position_and_bump(kRoleCurrent, 0);
        bool back_done = false;
        bool fetched_out_of_window = false;
        int back_fetches = 0;
        int back_iters = 0;
        for (; back_iters < 200; ++back_iters) {
            DecodeSnapshot snap = t.op_snapshot();
            snap.from = 0;
            snap.to = kSec;
            t.decode_some_snapshot(snap, 25, nullptr);
            t.evict_if_snapshot(0, snap);
            if (t.orig.ready_run(0, 4800) == 4800) {
                back_done = true;
                break;
            }
            int64_t lo = 0, hi = 0;
            if (t.next_fetch(64 * 1024, &lo, &hi)) {
                CHECK(lo >= 0 && hi > lo && hi <= static_cast<int64_t>(bytes.size()));
                ++back_fetches;
                if (hi > cfront_off) fetched_out_of_window = true;
                if (lo < prefix_end) {
                    const int64_t feed_hi = std::min(hi, prefix_end);
                    CHECK(t.feed(lo, bytes.data() + lo, static_cast<size_t>(feed_hi - lo)) == XC_OK);
                }
            }
        }
        t.info(&ti);
        if (!back_done || fetched_out_of_window || back_fetches == 0 || ti.error != 0) {
            std::printf("  final H2 back done=%d oow=%d fetches=%d iters=%d err=%d ready=%lld\n",
                        back_done ? 1 : 0, fetched_out_of_window ? 1 : 0, back_fetches, back_iters,
                        (int)ti.error, (long long)t.orig.ready_run(0, 4800));
        }
        CHECK(back_done);
        CHECK(back_iters < 200);
        CHECK(back_fetches > 0);
        CHECK(!fetched_out_of_window);
        CHECK(ti.error == 0 && !t.has_error());
        CHECK(t.orig.first_missing(0, 4800) == 4800);
        CHECK(!t.test_webm_pending_discovery_active());
        CHECK(!t.test_webm_scan_need_active());
    }

    // Hardening 1: malformed first audible packet with pk.start > 48 must not bypass the leading-gap
    // error when a cold seek lands directly on it with need close to its start.
    {
        auto tr = el(eb::kTracks,
                     el(eb::kTrackEntry,
                        cat({uint_el(eb::kTrackNumber, 1, 1), uint_el(eb::kTrackType, 2, 1),
                             el(eb::kCodecID, {'A', '_', 'O', 'P', 'U', 'S'}), el(eb::kCodecPrivate, head),
                             uint_el(eb::kCodecDelay, 6500000, 4)})));
        auto cl = cluster4(40, block_el(0, pkt));
        auto info = info_el(1000000, 100.0f);
        auto bytes = cat({el(eb::kEBML, {}), el(eb::kSegment, cat({info, tr, cl}))});
        auto sh = std::make_shared<Shared>();
        Track t(9801, sh, static_cast<int64_t>(bytes.size()), 0, false);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        const bool worked = t.decode_some(1600, 2000, 64, nullptr);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(!worked);
        CHECK(ti.error == XC_ERR_FORMAT && t.has_error());
        CHECK(t.orig.first_missing(1600, 2000) == 1600);
    }
#endif
}

// W3-G fix6 H1: ordered queued assignments/seeks carry control identities; an earlier assignment must not
// consume/clear a newer pending seek, including across gapless promotion in an in-flight render.
static void test_queued_seek_assignment_identity() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    const int64_t frames = 48000 * 8;
    std::vector<int16_t> pcm(static_cast<size_t>(frames) * 2, 0);
    fill_tone_pcm(pcm, frames, 440.0, 8000.0, 48000);
    // set_next(t), set_track(t, 0), seek(192000) queued before a render.
    {
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto t = make_pcm_track(*e, pcm, frames);
        CHECK(e->set_next(t) == XC_OK);
        CHECK(e->set_track(t, 0) == XC_OK);
        CHECK(t->op_snapshot().playhead == 0);
        CHECK(e->seek(192000) == XC_OK);
        CHECK(t->op_snapshot().playhead == 192000);
        std::vector<float> out(2 * 960, 0.f);
        e->render(out.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.cursor == 192000);
        CHECK(t->op_snapshot().playhead == 192000);
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // Two consecutive SetTrack assignments followed by Seek.
    {
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto t = make_pcm_track(*e, pcm, frames);
        CHECK(e->set_track(t, 0) == XC_OK);
        CHECK(e->set_track(t, 0) == XC_OK);
        CHECK(e->seek(192000) == XC_OK);
        std::vector<float> out(2 * 960, 0.f);
        e->render(out.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.cursor == 192000);
        CHECK(t->op_snapshot().playhead == 192000);
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // Promotion during an in-flight render must not lose a seek queued while the render is paused.
    {
        const int64_t cur_frames = 960;
        const int64_t next_frames = 48000 * 8;
        const int64_t target = 192000;
        const int64_t target2 = target + 48000;
        std::vector<int16_t> cur_pcm(static_cast<size_t>(cur_frames) * 2, 0);
        fill_tone_pcm(cur_pcm, cur_frames, 300.0, 8000.0, 48000);
        std::vector<int16_t> next_pcm(static_cast<size_t>(next_frames) * 2, 0);
        fill_tone_pcm(next_pcm, next_frames, 500.0, 8000.0, 48000);
        // M5/M2: make the unplayed head, inherited target, superseding target and following intervals
        // uniquely identifiable so crossfading from cursor zero cannot masquerade as requested PCM.
        fill_tone_pcm(next_pcm, next_frames, 300.0, 8000.0, 48000, 0, 960);
        fill_tone_pcm(next_pcm, next_frames, 1100.0, 8000.0, 48000, target, target + 960);
        fill_tone_pcm(next_pcm, next_frames, 1300.0, 8000.0, 48000, target + 960, target + 1920);
        fill_tone_pcm(next_pcm, next_frames, 1500.0, 8000.0, 48000, target2, target2 + 960);
        fill_tone_pcm(next_pcm, next_frames, 1700.0, 8000.0, 48000, target2 + 960, target2 + 1920);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto cur = make_pcm_track(*e, cur_pcm, cur_frames);
        auto nxt = make_pcm_track(*e, next_pcm, next_frames);
        CHECK(e->set_track(cur, 0) == XC_OK);
        CHECK(e->set_next(nxt) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 1920, 0.f);
        e->test_mixer_after_commands_arm(true);
        std::thread renderer([&] { e->render(out.data(), 1920); });
        CHECK(e->test_wait_mixer_after_commands_entered(3000));
        CHECK(e->seek(target) == XC_OK);
        e->test_mixer_after_commands_release();
        renderer.join();
        e->test_mixer_after_commands_arm(false);
        // M2: queue a second seek after promotion. The inherited command is Skipped, so the winning seek
        // must still know the promoted slot has never rendered audio and suppress the cursor-zero tail.
        CHECK(e->seek(target2) == XC_OK);
        // Next render drains the queued seeks against the promoted current track and renders the winning
        // target interval once; the following render must continue with its next consecutive interval.
        std::vector<float> out2(2 * 960, 0.f);
        e->render(out2.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == nxt->id);
        CHECK(st.cursor == target2 + 960);
        CHECK(nxt->op_snapshot().playhead == target2);
        CHECK(nxt->op_role() == kRoleCurrent);
        CHECK(cur->op_role() == kRoleNone);
        for (int i = 0; i < 960; ++i) {
            const float want = next_pcm[static_cast<size_t>(target2 + i) * 2] / 32768.0f;
            CHECK(std::fabs(out2[2 * i] - want) < 1e-4f);
            CHECK(std::fabs(out2[2 * i + 1] - want) < 1e-4f);
        }
        std::vector<float> out3(2 * 960, 0.f);
        e->render(out3.data(), 960);
        e->status(&st);
        CHECK(st.cursor == target2 + 1920);
        for (int i = 0; i < 960; ++i) {
            const float want = next_pcm[static_cast<size_t>(target2 + 960 + i) * 2] / 32768.0f;
            CHECK(std::fabs(out3[2 * i] - want) < 1e-4f);
            CHECK(std::fabs(out3[2 * i + 1] - want) < 1e-4f);
        }
        CHECK(nxt->op_snapshot().playhead == target2 + 1920);
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // M8: clearing a promoted, unrendered slot while its inherited seek is still queued must not fade
    // samples from the promoted track's unplayed head at cursor zero.
    {
        const int64_t cur_frames = 960;
        const int64_t next_frames = 48000 * 8;
        const int64_t target = 192000;
        std::vector<int16_t> cur_pcm(static_cast<size_t>(cur_frames) * 2, 0);
        fill_tone_pcm(cur_pcm, cur_frames, 300.0, 8000.0, 48000);
        std::vector<int16_t> next_pcm(static_cast<size_t>(next_frames) * 2, 0);
        fill_tone_pcm(next_pcm, next_frames, 500.0, 8000.0, 48000);
        fill_tone_pcm(next_pcm, next_frames, 300.0, 8000.0, 48000, 0, 960);
        fill_tone_pcm(next_pcm, next_frames, 1100.0, 8000.0, 48000, target, target + 960);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto cur = make_pcm_track(*e, cur_pcm, cur_frames);
        auto nxt = make_pcm_track(*e, next_pcm, next_frames);
        CHECK(e->set_track(cur, 0) == XC_OK);
        CHECK(e->set_next(nxt) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 1920, 0.f);
        e->test_mixer_after_commands_arm(true);
        std::thread renderer([&] { e->render(out.data(), 1920); });
        CHECK(e->test_wait_mixer_after_commands_entered(3000));
        CHECK(e->seek(target) == XC_OK);
        e->test_mixer_after_commands_release();
        renderer.join();
        e->test_mixer_after_commands_arm(false);
        CHECK(e->set_track(nullptr, 0) == XC_OK);
        std::vector<float> out2(2 * 960, 0.f);
        e->render(out2.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == 0);
        CHECK(st.state == XC_STOPPED);
        float peak = 0.f;
        for (float v : out2) peak = std::max(peak, std::fabs(v));
        CHECK(peak < 1e-6f);
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // M8: replacing a promoted, unrendered slot must start the replacement without fading the old
    // promoted track's unplayed head; compare unique replacement PCM with its normal fade-in.
    {
        const int64_t cur_frames = 960;
        const int64_t next_frames = 48000 * 8;
        const int64_t repl_frames = 48000 * 4;
        const int64_t target = 192000;
        std::vector<int16_t> cur_pcm(static_cast<size_t>(cur_frames) * 2, 0);
        fill_tone_pcm(cur_pcm, cur_frames, 300.0, 8000.0, 48000);
        std::vector<int16_t> next_pcm(static_cast<size_t>(next_frames) * 2, 0);
        fill_tone_pcm(next_pcm, next_frames, 500.0, 8000.0, 48000);
        fill_tone_pcm(next_pcm, next_frames, 300.0, 8000.0, 48000, 0, 960);
        fill_tone_pcm(next_pcm, next_frames, 1100.0, 8000.0, 48000, target, target + 960);
        std::vector<int16_t> repl_pcm(static_cast<size_t>(repl_frames) * 2, 0);
        fill_tone_pcm(repl_pcm, repl_frames, 1900.0, 8000.0, 48000);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto cur = make_pcm_track(*e, cur_pcm, cur_frames);
        auto nxt = make_pcm_track(*e, next_pcm, next_frames);
        auto repl = make_pcm_track(*e, repl_pcm, repl_frames);
        CHECK(e->set_track(cur, 0) == XC_OK);
        CHECK(e->set_next(nxt) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 1920, 0.f);
        e->test_mixer_after_commands_arm(true);
        std::thread renderer([&] { e->render(out.data(), 1920); });
        CHECK(e->test_wait_mixer_after_commands_entered(3000));
        CHECK(e->seek(target) == XC_OK);
        e->test_mixer_after_commands_release();
        renderer.join();
        e->test_mixer_after_commands_arm(false);
        CHECK(e->set_track(repl, 0) == XC_OK);
        std::vector<float> out2(2 * 960, 0.f);
        e->render(out2.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == repl->id);
        CHECK(repl->op_role() == kRoleCurrent);
        CHECK(nxt->op_role() == kRoleNone);
        float fade = 0.f;
        const float fade_step = 1.f / (15.f * 48000.f / 1000.f);
        for (int i = 0; i < 960; ++i) {
            fade = std::min(1.f, fade + fade_step);
            const float want = (repl_pcm[static_cast<size_t>(i) * 2] / 32768.0f) * fade;
            CHECK(std::fabs(out2[2 * i] - want) < 1e-4f);
            CHECK(std::fabs(out2[2 * i + 1] - want) < 1e-4f);
        }
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // H1b: seek(192000) followed by set_next(B) while the A->B promotion render is paused. The pending
    // seek must follow the promoted current slot and render the target once, not be lost/near zero.
    {
        const int64_t cur_frames = 960;
        const int64_t next_frames = 48000 * 8;
        const int64_t target = 192000;
        std::vector<int16_t> cur_pcm(static_cast<size_t>(cur_frames) * 2, 0);
        fill_tone_pcm(cur_pcm, cur_frames, 300.0, 8000.0, 48000);
        std::vector<int16_t> next_pcm(static_cast<size_t>(next_frames) * 2, 0);
        fill_tone_pcm(next_pcm, next_frames, 500.0, 8000.0, 48000);
        fill_tone_pcm(next_pcm, next_frames, 300.0, 8000.0, 48000, 0, 960);
        fill_tone_pcm(next_pcm, next_frames, 1100.0, 8000.0, 48000, target, target + 960);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto cur = make_pcm_track(*e, cur_pcm, cur_frames);
        auto nxt = make_pcm_track(*e, next_pcm, next_frames);
        CHECK(e->set_track(cur, 0) == XC_OK);
        CHECK(e->set_next(nxt) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 1920, 0.f);
        e->test_mixer_after_commands_arm(true);
        std::thread renderer([&] { e->render(out.data(), 1920); });
        CHECK(e->test_wait_mixer_after_commands_entered(3000));
        CHECK(e->seek(target) == XC_OK);
        CHECK(e->set_next(nxt) == XC_OK);  // re-publish B next while seek waits to be consumed
        e->test_mixer_after_commands_release();
        renderer.join();
        e->test_mixer_after_commands_arm(false);
        std::vector<float> out2(2 * 960, 0.f);
        e->render(out2.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == nxt->id);
        CHECK(st.cursor == target + 960);
        CHECK(nxt->op_role() == kRoleCurrent);
        CHECK(cur->op_role() == kRoleNone);
        CHECK(!nxt->op_pending());
        CHECK(nxt->op_snapshot().playhead == target);
        for (int i = 0; i < 960; ++i) {
            const float want = next_pcm[static_cast<size_t>(target + i) * 2] / 32768.0f;
            CHECK(std::fabs(out2[2 * i] - want) < 1e-4f);
            CHECK(std::fabs(out2[2 * i + 1] - want) < 1e-4f);
        }
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // H1b: B precedes A in held_, and promotion wins between seek sequence publication and token publication.
    // The seek must validate role, retry routing to the promoted current B, and render its target once.
    {
        const int64_t cur_frames = 960;
        const int64_t next_frames = 48000 * 8;
        const int64_t target = 192000;
        std::vector<int16_t> cur_pcm(static_cast<size_t>(cur_frames) * 2, 0);
        fill_tone_pcm(cur_pcm, cur_frames, 300.0, 8000.0, 48000);
        std::vector<int16_t> next_pcm(static_cast<size_t>(next_frames) * 2, 0);
        fill_tone_pcm(next_pcm, next_frames, 500.0, 8000.0, 48000);
        fill_tone_pcm(next_pcm, next_frames, 300.0, 8000.0, 48000, 0, 960);
        fill_tone_pcm(next_pcm, next_frames, 1100.0, 8000.0, 48000, target, target + 960);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto cur = make_pcm_track(*e, cur_pcm, cur_frames);
        auto nxt = make_pcm_track(*e, next_pcm, next_frames);
        CHECK(e->set_next(nxt) == XC_OK);   // B first in held_
        CHECK(e->set_track(cur, 0) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 1920, 0.f);
        e->test_mixer_after_commands_arm(true);
        std::thread renderer([&] { e->render(out.data(), 1920); });
        CHECK(e->test_wait_mixer_after_commands_entered(3000));
        track_ctrl_publish_test_arm(true);
        int seek_rc = XC_ERR_STATE;
        std::thread seeker([&] { seek_rc = e->seek(target); });
        const bool ctrl_paused = track_ctrl_publish_test_wait_entered(3000);
        CHECK(ctrl_paused);
        // Seek holds slot_transition_ through token publication: release the seek first, then let the
        // promotion complete (it inherits the pending seek) before the next callback consumes it.
        track_ctrl_publish_test_release();
        seeker.join();
        track_ctrl_publish_test_arm(false);
        track_ctrl_publish_test_release();
        CHECK(seek_rc == XC_OK);
        CHECK(nxt->op_role() == kRoleNext);
        CHECK(cur->op_role() == kRoleCurrent);
        e->test_mixer_after_commands_release();
        renderer.join();
        e->test_mixer_after_commands_arm(false);
        CHECK(nxt->op_role() == kRoleCurrent);
        CHECK(cur->op_role() == kRoleNone);
        std::vector<float> out2(2 * 960, 0.f);
        e->render(out2.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == nxt->id);
        CHECK(st.cursor == target + 960);
        CHECK(nxt->op_snapshot().playhead == target);
        for (int i = 0; i < 960; ++i) {
            const float want = next_pcm[static_cast<size_t>(target + i) * 2] / 32768.0f;
            CHECK(std::fabs(out2[2 * i] - want) < 1e-4f);
            CHECK(std::fabs(out2[2 * i + 1] - want) < 1e-4f);
        }
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // H2 (Neon native final): B precedes A in held_; pause seek after observing B as kRoleNext via the
    // generation-bump commit hook (while it still owns slot_transition_), verify promotion is serialized,
    // then let seek publish on A and A->B promotion complete; the queued seek must apply to promoted B.
    {
        const int64_t cur_frames = 960;
        const int64_t next_frames = 48000 * 8;
        std::vector<int16_t> cur_pcm(static_cast<size_t>(cur_frames) * 2, 0);
        fill_tone_pcm(cur_pcm, cur_frames, 300.0, 8000.0, 48000);
        std::vector<int16_t> next_pcm(static_cast<size_t>(next_frames) * 2, 0);
        fill_tone_pcm(next_pcm, next_frames, 500.0, 8000.0, 48000);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto cur = make_pcm_track(*e, cur_pcm, cur_frames);
        auto nxt = make_pcm_track(*e, next_pcm, next_frames);
        CHECK(e->set_next(nxt) == XC_OK);  // B first in held_
        CHECK(e->set_track(cur, 0) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 1920, 0.f);
        e->test_mixer_after_commands_arm(true);
        std::thread renderer([&] { e->render(out.data(), 1920); });
        CHECK(e->test_wait_mixer_after_commands_entered(3000));
        const int64_t target = 192000;
        track_op_commit_test_arm(true);
        int seek_rc = XC_ERR_STATE;
        std::thread seeker([&] { seek_rc = e->seek(target); });
        const bool paused_at_b = track_op_commit_test_wait_entered(3000);
        CHECK(paused_at_b);
        // We are paused in B's kRoleNext generation bump, before A is inspected, while seek owns the
        // slot-transition serialization.
        CHECK(e->test_slot_transition_held());
        CHECK(nxt->op_role() == kRoleNext);
        CHECK(cur->op_role() == kRoleCurrent);
        // Resume seek first: it routes to A and publishes the pending seek; then release the paused
        // renderer so promotion A->B inherits the pending seek and the next callback consumes it on B.
        track_op_commit_test_release();
        seeker.join();
        track_op_commit_test_arm(false);
        CHECK(seek_rc == XC_OK);
        CHECK(!e->test_slot_transition_held());
        CHECK(nxt->op_role() == kRoleNext);
        CHECK(cur->op_role() == kRoleCurrent);
        e->test_mixer_after_commands_release();
        renderer.join();
        e->test_mixer_after_commands_arm(false);
        CHECK(nxt->op_role() == kRoleCurrent);
        CHECK(cur->op_role() == kRoleNone);
        std::vector<float> out2(2 * 960, 0.f);
        e->render(out2.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == nxt->id);
        CHECK(st.cursor == target + 960);
        CHECK(nxt->op_snapshot().playhead == target);
        for (int i = 0; i < 960; ++i) {
            const float want = next_pcm[static_cast<size_t>(target + i) * 2] / 32768.0f;
            CHECK(std::fabs(out2[2 * i] - want) < 1e-4f);
            CHECK(std::fabs(out2[2 * i + 1] - want) < 1e-4f);
        }
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // H1a: newer current assignment during in-flight render must abort promotion (A stays current, no
    // partially committed transition, B never left with a pending bit, and A's authoritative position
    // continues advancing across subsequent renders).
    {
        const int64_t cur_frames = 4800;
        const int64_t next_frames = 48000 * 8;
        std::vector<int16_t> cur_pcm(static_cast<size_t>(cur_frames) * 2, 0);
        fill_tone_pcm(cur_pcm, cur_frames, 300.0, 8000.0, 48000);
        std::vector<int16_t> next_pcm(static_cast<size_t>(next_frames) * 2, 0);
        fill_tone_pcm(next_pcm, next_frames, 500.0, 8000.0, 48000);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto a = make_pcm_track(*e, cur_pcm, cur_frames);
        auto b = make_pcm_track(*e, next_pcm, next_frames);
        CHECK(e->set_track(a, 0) == XC_OK);
        CHECK(e->set_next(b) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 9600, 0.f);
        e->test_mixer_after_commands_arm(true);
        std::thread renderer([&] { e->render(out.data(), 9600); });
        CHECK(e->test_wait_mixer_after_commands_entered(3000));
        CHECK(e->set_track(a, 0) == XC_OK);  // newer assignment while renderer is paused before mixer
        e->test_mixer_after_commands_release();
        renderer.join();
        e->test_mixer_after_commands_arm(false);
        CHECK(a->op_role() == kRoleCurrent);
        CHECK(b->op_role() == kRoleNext);
        CHECK(!b->op_pending());
        std::vector<float> out2(2 * 960, 0.f);
        e->render(out2.data(), 960);  // applies the newer A assignment from cursor 0
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == a->id);
        const int64_t cursor_after_reset = st.cursor;
        CHECK(cursor_after_reset > 0 && cursor_after_reset < 960);
        CHECK(a->op_role() == kRoleCurrent);
        CHECK(b->op_role() == kRoleNext);
        CHECK(!b->op_pending());
        e->render(out2.data(), 960);  // next consecutive block advances A's authoritative position
        e->status(&st);
        CHECK(st.track_id == a->id);
        CHECK(st.cursor == cursor_after_reset + 960);
        CHECK(a->op_snapshot().playhead == st.cursor);
        CHECK(b->op_role() == kRoleNext);
        CHECK(!b->op_pending());
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // Medium: queued current/next alias detection must use ordered structural slot transitions even when an
    // earlier assignment is skipped by position/command supersession. A current, queue set_track(B),
    // set_next(A), set_track(C): C must still promote A after C ends.
    {
        const int64_t short_frames = 960;
        std::vector<int16_t> pcm_a(static_cast<size_t>(short_frames) * 2, 0);
        std::vector<int16_t> pcm_b(static_cast<size_t>(short_frames) * 2, 0);
        std::vector<int16_t> pcm_c(static_cast<size_t>(short_frames) * 2, 0);
        fill_tone_pcm(pcm_a, short_frames, 300.0, 8000.0, 48000);
        fill_tone_pcm(pcm_b, short_frames, 400.0, 8000.0, 48000);
        fill_tone_pcm(pcm_c, short_frames, 500.0, 8000.0, 48000);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto a = make_pcm_track(*e, pcm_a, short_frames);
        auto b = make_pcm_track(*e, pcm_b, short_frames);
        auto c = make_pcm_track(*e, pcm_c, short_frames);
        CHECK(e->set_track(a, 0) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 960, 0.f);
        e->render(out.data(), 960);  // establish A current/playing
        CHECK(e->set_track(b, 0) == XC_OK);
        CHECK(e->set_next(a) == XC_OK);
        CHECK(e->set_track(c, 0) == XC_OK);
        e->render(out.data(), 960);  // drain queued structural transitions and play C through its end
        e->render(out.data(), 960);  // C ends -> legitimate next A promotes
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == a->id);
        CHECK(a->op_role() == kRoleCurrent);
        CHECK(c->op_role() == kRoleNone);
        CHECK(!a->op_pending());
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // H1a: replacing current with C during in-flight promotion must never leave two kRoleCurrent tracks.
    {
        const int64_t cur_frames = 960;
        const int64_t next_frames = 48000 * 8;
        std::vector<int16_t> pcm_a(static_cast<size_t>(next_frames) * 2, 0);
        std::vector<int16_t> pcm_b(static_cast<size_t>(next_frames) * 2, 0);
        std::vector<int16_t> pcm_c(static_cast<size_t>(next_frames) * 2, 0);
        fill_tone_pcm(pcm_a, next_frames, 300.0, 8000.0, 48000);
        fill_tone_pcm(pcm_b, next_frames, 500.0, 8000.0, 48000);
        fill_tone_pcm(pcm_c, next_frames, 700.0, 8000.0, 48000);
        std::vector<int16_t> short_a(pcm_a.begin(), pcm_a.begin() + cur_frames * 2);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto a = make_pcm_track(*e, short_a, cur_frames);
        auto b = make_pcm_track(*e, pcm_b, next_frames);
        auto c = make_pcm_track(*e, pcm_c, next_frames);
        CHECK(e->set_track(a, 0) == XC_OK);
        CHECK(e->set_next(b) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 1920, 0.f);
        e->test_mixer_after_commands_arm(true);
        std::thread renderer([&] { e->render(out.data(), 1920); });
        CHECK(e->test_wait_mixer_after_commands_entered(3000));
        CHECK(e->set_track(c, 0) == XC_OK);  // newer current assignment during promotion interval
        e->test_mixer_after_commands_release();
        renderer.join();
        e->test_mixer_after_commands_arm(false);
        auto current_count = [&] {
            int n = 0;
            if (a->op_role() == kRoleCurrent) ++n;
            if (b->op_role() == kRoleCurrent) ++n;
            if (c->op_role() == kRoleCurrent) ++n;
            return n;
        };
        CHECK(current_count() == 1);
        CHECK(c->op_role() == kRoleCurrent);
        CHECK(b->op_role() == kRoleNext);
        std::vector<float> out2(2 * 960, 0.f);
        e->render(out2.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == c->id);
        CHECK(current_count() == 1);
        CHECK(c->op_role() == kRoleCurrent);
        CHECK(b->op_role() == kRoleNext);
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // H1b: A already current; queue seek(S) then set_next(A). The alias is a cancellation-only generation
    // bump; it must not supersede the queued seek or detach A on same-track promotion.
    {
        const int64_t frames = 48000 * 8;
        std::vector<int16_t> pcm(static_cast<size_t>(frames) * 2, 0);
        fill_tone_pcm(pcm, frames, 440.0, 8000.0, 48000);
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto a = make_pcm_track(*e, pcm, frames);
        CHECK(e->set_track(a, 0) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        std::vector<float> out(2 * 960, 0.f);
        e->render(out.data(), 960);
        const int64_t target = 192000;
        CHECK(e->seek(target) == XC_OK);
        CHECK(e->set_next(a) == XC_OK);
        e->render(out.data(), 960);
        xc_engine_status st{};
        e->status(&st);
        CHECK(a->op_role() == kRoleCurrent);
        CHECK(a->op_snapshot().playhead == target);
        CHECK(!a->op_pending());
        CHECK(st.cursor >= target);
        // Same-track assignment as next must not promote and then detach the same object at end.
        const int64_t short_frames = 960;
        std::vector<int16_t> short_pcm(static_cast<size_t>(short_frames) * 2, 0);
        fill_tone_pcm(short_pcm, short_frames, 500.0, 8000.0, 48000);
        auto b = make_pcm_track(*e, short_pcm, short_frames);
        CHECK(e->set_track(b, 0) == XC_OK);
        CHECK(e->play(0) == XC_OK);
        CHECK(e->set_next(b) == XC_OK);
        bool ended_b = false;
        xc_event ev{};
        for (int i = 0; i < 40 && !ended_b; ++i) {
            e->render(out.data(), 960);
            while (e->poll_event(&ev)) {
                if (ev.type == XC_EV_TRACK_ENDED && ev.track_id == b->id) ended_b = true;
            }
        }
        CHECK(ended_b);
        CHECK(b->op_role() == kRoleCurrent);
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
    // H1a: already assigned next B, then queue set_next(nullptr), set_track(B, 0), seek(192000). The old
    // callback detachment must not clear B's newer current role, and the final current assignment must
    // establish kRoleCurrent independently of seek supersession so fresh uncached PCM is decoded.
    {
        auto file = tone_webm();
        auto e = std::make_unique<Engine>(48000, 0);
        e->test_set_auto_housekeeping(false);
        e->test_set_fake_device(true);
        auto b = std::make_shared<Track>(e->next_track_id(), e->shared(), static_cast<int64_t>(file.size()), 0);
        CHECK(b->feed(0, file.data(), file.size()) == XC_OK);
        CHECK(b->ready.load());
        const int64_t target = 192000;
        CHECK(b->orig.first_missing(target, target + 4800) == target);
        // Hold the next worker before it decodes the prefetched head so the target stays genuinely uncached.
        local_test::decode_dispatch_gate_arm(true, kRoleNext);
        CHECK(e->set_next(b) == XC_OK);
        std::vector<float> out(2 * 960, 0.f);
        e->render(out.data(), 960);  // establish cb_.next == B
        CHECK(local_test::decode_dispatch_gate_wait_entered(5000));
        CHECK(b->op_role() == kRoleNext);
        CHECK(b->orig.first_missing(target, target + 4800) == target);
        CHECK(e->set_next(nullptr) == XC_OK);
        CHECK(e->set_track(b, 0) == XC_OK);
        CHECK(e->seek(target) == XC_OK);
        e->render(out.data(), 960);  // drain detach -> assignment -> seek
        CHECK(b->op_role() == kRoleCurrent);
        CHECK(!b->op_pending());
        xc_engine_status st{};
        e->status(&st);
        CHECK(st.track_id == b->id);
        CHECK(st.cursor == target);
        CHECK(b->op_snapshot().playhead == target);
        local_test::decode_dispatch_gate_release();
        local_test::decode_dispatch_gate_arm(false, kRoleNext);
        bool fresh = false;
        for (int i = 0; i < 5000; ++i) {
            if (b->orig.first_missing(target, target + 4800) == target + 4800) {
                fresh = true;
                break;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(fresh);
        CHECK(b->op_role() == kRoleCurrent);
        local_test::decode_dispatch_gate_release();
        local_test::decode_dispatch_gate_arm(false, kRoleNext);
        e->stop();
        e->set_track(nullptr, 0);
        e->test_set_fake_device(false);
    }
#endif
}

// W3-G fix6 H2: callback publication must never roll back a generation after a concurrent control update
// or reservation toggle; the stale snapshot from the publication interval must stay invalid.
static void test_callback_generation_no_rollback() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    for (int toggle_case = 0; toggle_case < 2; ++toggle_case) {
        auto sh = std::make_shared<Shared>();
        Track t(900 + toggle_case, sh, 4096, 0);
        t.set_role_and_bump(kRoleCurrent);
        const int64_t target1 = 1000;
        const int64_t target2 = 2000;
        const uint64_t expected1 = t.ctrl_request_seek(target1, 1);
        track_cb_commit_test_arm(true);
        TrackOpResult cb_res = TrackOpResult::Applied;
        int64_t cursor = -1;
        std::thread cb([&] { cb_res = t.cb_apply_seek(1, expected1, target1, &cursor); });
        const bool cb_paused = track_cb_commit_test_wait_entered(3000);
        CHECK(cb_paused);
        const DecodeSnapshot published = t.op_snapshot();
        CHECK(published.role == kRoleCurrent && published.playhead == target1);
        track_ctrl_publish_test_arm(true);
        uint64_t expected2 = 0;
        std::thread ctrl([&] { expected2 = t.ctrl_request_seek(target2, 2); });
        const bool ctrl_paused = track_ctrl_publish_test_wait_entered(3000);
        CHECK(ctrl_paused);
        if (toggle_case) {
            const DecodeSnapshot snap = t.op_snapshot();
            CHECK(snap.gen == published.gen && snap.playhead == target1);
            CHECK(t.op_reserve_snapshot(snap));  // concurrent reservation toggle during the interval
        }
        track_cb_commit_test_release();
        cb.join();
        track_cb_commit_test_arm(false);
        CHECK(cb_res == TrackOpResult::Skipped);
        CHECK(cursor == -1);
        // Externally observable generation must not regress to the pre-callback token.
        CHECK(t.op_generation() == published.gen);
        CHECK(t.op_snapshot().playhead == target1);
        track_ctrl_publish_test_release();
        ctrl.join();
        track_ctrl_publish_test_arm(false);
        (void)expected2;
        CHECK(t.op_role() == kRoleCurrent);
        CHECK(t.op_snapshot().playhead == target2);
        CHECK(t.op_generation() > published.gen);
        CHECK(!t.op_matches(published));
        CHECK(!t.op_reserve_snapshot(published));
        sh->retirer.collect(~0ull, true);
    }
    // Pre-CAS ownership regression: the callback reads sequence 1 and pauses before loading the token; a
    // newer same-position seek publishes sequence 2; the older callback must reject the token without
    // clearing sequence 2's pending bit (which would otherwise let render progress overwrite the target).
    {
        auto sh = std::make_shared<Shared>();
        Track t(902, sh, 4096, 0);
        t.set_role_and_bump(kRoleCurrent);
        const int64_t target = 1000;
        const uint64_t expected1 = t.ctrl_request_seek(target, 1);
        track_cb_precommit_test_arm(true);
        TrackOpResult cb_res = TrackOpResult::Applied;
        int64_t cursor = -1;
        std::thread cb([&] { cb_res = t.cb_apply_seek(1, expected1, target, &cursor); });
        CHECK(track_cb_precommit_test_wait_entered(3000));
        const uint64_t expected2 = t.ctrl_request_seek(target, 2);  // newer same-target semantic seek
        CHECK(t.op_pending());
        const uint64_t newer_gen = t.op_generation();
        track_cb_precommit_test_release();
        cb.join();
        track_cb_precommit_test_arm(false);
        CHECK(cb_res == TrackOpResult::Skipped);
        CHECK(cursor == -1);
        CHECK(t.op_pending());
        CHECK(t.op_snapshot().playhead == target);
        CHECK(t.op_generation() == newer_gen);
        CHECK(!t.update_render_progress(newer_gen, 2880));  // pending newer seek blocks progress overwrite
        CHECK(t.op_snapshot().playhead == target);
        int64_t cursor2 = -1;
        CHECK(t.cb_apply_seek(2, expected2, target, &cursor2) == TrackOpResult::Applied);
        CHECK(cursor2 == target && !t.op_pending());
        sh->retirer.collect(~0ull, true);
    }
    track_cb_commit_test_release();
    track_cb_commit_test_arm(false);
    track_cb_precommit_test_release();
    track_cb_precommit_test_arm(false);
    track_ctrl_publish_test_release();
    track_ctrl_publish_test_arm(false);
#endif
}

// W3-G fix6 H6: a stopped-device seek must use the writer-lock-protected readiness query (never the
// lock-free callback pointer dereference whose page can be reclaimed immediately while idle).
static void test_stopped_seek_readiness_query() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    const int64_t frames = 48000 * 4;
    std::vector<int16_t> pcm(static_cast<size_t>(frames) * 2, 0);
    fill_tone_pcm(pcm, frames, 440.0, 8000.0, 48000);
    Engine e(48000, 0);
    e.test_set_auto_housekeeping(false);
    auto t = make_pcm_track(e, pcm, frames);
    CHECK(e.set_track(t, 0) == XC_OK);
    CHECK(e.play(0) == XC_OK);
    std::vector<float> out(2 * 960, 0.f);
    for (int i = 0; i < 4; ++i) e.render(out.data(), 960);
    xc_engine_status st{};
    e.status(&st);
    CHECK(st.state == XC_PLAYING && st.buffering == 0);
    CHECK(e.stop() == XC_OK);
    const int64_t target = 2 * 48000;
    pcmstore_test_ready_run_gate_arm(true);
    std::atomic<bool> seek_done{false};
    int seek_rc = XC_ERR_STATE;
    std::thread seeker([&] {
        seek_rc = e.seek(target);
        seek_done.store(true, std::memory_order_release);
    });
    bool gate_entered = false;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
    while (!seek_done.load(std::memory_order_acquire) && std::chrono::steady_clock::now() < deadline) {
        if (pcmstore_test_ready_run_gate_entered()) {
            gate_entered = true;
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    if (gate_entered) pcmstore_test_ready_run_gate_release();
    seeker.join();
    pcmstore_test_ready_run_gate_release();
    pcmstore_test_ready_run_gate_arm(false);
    CHECK(!gate_entered);  // stopped control path never entered the lock-free ready_run dereference
    CHECK(seek_rc == XC_OK);
    e.status(&st);
    CHECK(st.cursor == target);
    CHECK(t->op_snapshot().playhead == target);
    e.set_track(nullptr, 0);
#endif
}

// W3-G fix6 H6: readiness is bound to the exact page instance copied, and an evicted page is retained
// through the callback grace period even when a replacement page is published before the copy proceeds.
static void test_pcm_readiness_page_replacement() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    auto sh = std::make_shared<Shared>();
    PcmStore p;
    p.init(48000 * 2);
    std::vector<int16_t> oldpcm(960 * 2, 111);
    std::vector<int16_t> newpcm(480 * 2, 222);
    CHECK(p.write(0, oldpcm.data(), 960));
    CHECK(p.ready_run(0, 960) == 960);
    pcmstore_test_read_ready_gate_arm(true);
    std::vector<int16_t> out(960 * 2, 0);
    int64_t got = 0;
    std::thread reader([&] { got = p.read_ready(0, 960, out.data()); });
    CHECK(pcmstore_test_read_ready_gate_wait_entered(3000));
    // Replace page 0 with a new page holding only 480 frames (incomplete block) while the reader is between
    // readiness observation and copy.
    p.evict_outside(48000, 48000, &sh->retirer, &sh->gen);
    CHECK(p.write(0, newpcm.data(), 480));
    CHECK(p.ready_run(0, 960) == 0);
    pcmstore_test_read_ready_gate_release();
    reader.join();
    pcmstore_test_read_ready_gate_arm(false);
    CHECK(got == 960);
    bool all_old = true;
    for (int16_t v : out) {
        if (v != 111) {
            all_old = false;
            break;
        }
    }
    CHECK(all_old);  // no replacement samples and no zeros leaked into the bound 960-frame read
    std::vector<int16_t> second(960 * 2, 0);
    CHECK(p.read_ready(0, 960, second.data()) == 0);
    sh->retirer.collect(~0ull, true);
#endif
}

// W3-G fix5: partial worker startup rolls back joinable workers instead of std::terminate.
static void test_engine_partial_start_rollback() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    for (int fail_ordinal : {2, 3, 4}) {
        engine_test_fail_thread_create(fail_ordinal);
        xc_engine* bad = xc_engine_create(48000, 0);
        CHECK(bad == nullptr);
        if (bad) xc_engine_destroy(bad);
        engine_test_fail_thread_create(0);
        xc_engine* good = xc_engine_create(48000, 0);
        CHECK(good != nullptr);
        if (good) xc_engine_destroy(good);
    }
#endif
}

// W3-G Astra2033 H4: deterministic forced scheduling order where the other decoder collects the retirement
// grace lambda and cleanup drains all already-queued references before housekeeping erases held_. A guaranteed
// local strong reference must span held_.erase() and the final Track destructor must run on cleanup, never on
// a decoder worker.
static void test_cleanup_final_destructor_handoff() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    track_test_reset_decoder_destroy_count();
    Engine e(48000, 0);
    const int64_t frames = 4800;
    std::vector<int16_t> pcm(static_cast<size_t>(frames) * 2, 0);
    fill_tone_pcm(pcm, frames, 300.0, 8000.0, 48000);
    auto t = make_pcm_track(e, pcm, frames);
    std::weak_ptr<Track> wt = t;
    CHECK(e.set_track(t, 0) == XC_OK);
    t.reset();  // engine held_ holds the only remaining reference
    e.test_housekeeping_gate_arm(true);
    CHECK(e.set_track(nullptr, 0) == XC_OK);
    const bool entered = e.test_housekeeping_gate_wait_entered(5000);
    CHECK(entered);
    if (entered) {
        // Callback is idle: collect the retirement-grace lambda and wait for cleanup to drain every queued
        // reference while housekeeping is still paused before removing held_'s reference.
        e.shared()->retirer.collect(&e.shared()->gen);
        CHECK(e.test_wait_cleanup_idle(3000));
        CHECK(!wt.expired());
        CHECK(track_test_decoder_destroy_count() == 0);
        e.test_housekeeping_gate_release();
        bool expired = false;
        for (int i = 0; i < 5000; ++i) {
            if (wt.expired()) {
                expired = true;
                break;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(expired);
        CHECK(track_test_decoder_destroy_count() == 0);
    } else {
        e.test_housekeeping_gate_release();
    }
    e.test_housekeeping_gate_arm(false);
    e.test_housekeeping_gate_release();
    CHECK(track_test_decoder_destroy_count() == 0);
#endif
}

// Astra final H1: the decoder worker's final local track reference must be moved into the cleanup node
// before enqueueing. Deterministically pause the next decoder between enqueue and re-lock after it
// snapshotted an unready track; cleanup must be able to destroy the track while the worker is paused,
// leaving zero decoder-thread destructions and control mutations responsive.
static void test_cleanup_worker_handoff_transfer() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    track_test_reset_decoder_destroy_count();
    Engine e(48000, 0);
    auto t = std::make_shared<Track>(e.next_track_id(), e.shared(), 1, 0);
    t->ready.store(false, std::memory_order_release);
    std::weak_ptr<Track> wt = t;
    e.test_worker_gate_arm(true);
    CHECK(e.set_next(t) == XC_OK);
    t.reset();  // only held_ and the snapshot retained by the paused next decoder remain
    const bool worker_entered = e.test_wait_worker_gate_entered(3000);
    CHECK(worker_entered);
    e.test_housekeeping_gate_arm(true);
    CHECK(e.set_next(nullptr) == XC_OK);
    const bool hk_entered = e.test_housekeeping_gate_wait_entered(5000);
    CHECK(hk_entered);
    if (worker_entered && hk_entered) {
        e.shared()->retirer.collect(&e.shared()->gen);
        CHECK(e.test_wait_cleanup_idle(3000));
        e.test_housekeeping_gate_release();
        bool only_worker = false;
        for (int i = 0; i < 5000 && !only_worker; ++i) {
            if (wt.use_count() == 1 && e.test_wait_cleanup_idle(100)) only_worker = true;
            else std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(only_worker);
        if (only_worker) {
            CHECK(!wt.expired());
            CHECK(track_test_decoder_destroy_count() == 0);
            e.test_handoff_gate_arm(true);
            e.test_worker_gate_arm(false);  // resume the next decoder into the handoff
            const bool handoff_entered = e.test_handoff_gate_wait_entered(5000);
            CHECK(handoff_entered);
            if (handoff_entered) {
                CHECK(e.test_wait_cleanup_idle(3000));
                bool expired = false;
                for (int i = 0; i < 5000; ++i) {
                    if (wt.expired()) {
                        expired = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(expired);
                CHECK(track_test_decoder_destroy_count() == 0);
                // The paused decoder must not hold mu_ while cleanup destroys the track: a control mutation
                // from another thread has to complete without waiting for the gate.
                auto other = std::make_shared<Track>(e.next_track_id(), e.shared(), 1, 0);
                other->ready.store(false, std::memory_order_release);
                std::atomic<bool> control_done{false};
                std::atomic<int> control_rc{XC_ERR_STATE};
                std::thread ctl([&] {
                    control_rc.store(e.set_next(other), std::memory_order_release);
                    control_done.store(true, std::memory_order_release);
                });
                bool responded = false;
                for (int i = 0; i < 3000 && !responded; ++i) {
                    responded = control_done.load(std::memory_order_acquire);
                    if (!responded) std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(responded);
                e.test_handoff_gate_release();
                ctl.join();
                CHECK(control_rc.load(std::memory_order_acquire) == XC_OK);
                e.set_next(nullptr);
            } else {
                e.test_handoff_gate_release();
            }
            e.test_handoff_gate_arm(false);
        }
    }
    e.test_housekeeping_gate_arm(false);
    e.test_housekeeping_gate_release();
    e.test_worker_gate_arm(false);
    CHECK(track_test_decoder_destroy_count() == 0);
#endif
}

// Astra second-final M1: retirement-batch allocation failure must not throw through the decoder worker's
// snapshot unwinding and destroy an otherwise unreferenced track on the decoder thread.
static void test_cleanup_worker_collect_alloc_failure() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    track_test_reset_decoder_destroy_count();
    retirer_test_fail_batch_alloc(0);
    Engine e(48000, 0);
    auto t = std::make_shared<Track>(e.next_track_id(), e.shared(), 1, 0);
    t->ready.store(false, std::memory_order_release);
    std::weak_ptr<Track> wt = t;
    e.test_worker_gate_arm(true);
    CHECK(e.set_next(t) == XC_OK);
    t.reset();  // only held_ and the paused next decoder snapshot remain
    const bool worker_entered = e.test_wait_worker_gate_entered(3000);
    CHECK(worker_entered);
    e.test_housekeeping_gate_arm(true);
    CHECK(e.set_next(nullptr) == XC_OK);
    const bool hk_entered = e.test_housekeeping_gate_wait_entered(5000);
    CHECK(hk_entered);
    if (worker_entered && hk_entered) {
        e.shared()->retirer.collect(&e.shared()->gen);
        CHECK(e.test_wait_cleanup_idle(3000));
        e.test_housekeeping_gate_release();
        bool only_worker = false;
        for (int i = 0; i < 5000 && !only_worker; ++i) {
            if (wt.use_count() == 1 && e.test_wait_cleanup_idle(100)) only_worker = true;
            else std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(only_worker);
        if (only_worker) {
            CHECK(!wt.expired());
            CHECK(track_test_decoder_destroy_count() == 0);
            // Pause the current decoder inside collect() so the injected allocation failure is consumed by
            // the next decoder's collect() call immediately before its track handoff.
            retirer_test_collect_gate_arm(true);
            const bool collect_paused = retirer_test_collect_gate_wait_entered(5000);
            CHECK(collect_paused);
            if (collect_paused) {
                auto sh = e.shared();
                sh->retirer.retire([]() {}, sh->gen.load(std::memory_order_acquire));
                retirer_test_fail_batch_alloc(1);
                e.test_worker_gate_arm(false);  // resume the next decoder
                bool expired = false;
                for (int i = 0; i < 5000; ++i) {
                    if (wt.expired()) {
                        expired = true;
                        break;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                CHECK(expired);
                CHECK(retirer_test_fail_batch_alloc_remaining() == 0);  // failure was actually injected
                CHECK(track_test_decoder_destroy_count() == 0);
                CHECK(e.test_wait_cleanup_idle(3000));
                retirer_test_collect_gate_release();
            } else {
                retirer_test_collect_gate_release();
            }
            retirer_test_collect_gate_arm(false);
            retirer_test_fail_batch_alloc(0);
        }
    }
    e.test_housekeeping_gate_arm(false);
    e.test_housekeeping_gate_release();
    e.test_worker_gate_arm(false);
    retirer_test_fail_batch_alloc(0);
    CHECK(track_test_decoder_destroy_count() == 0);
#endif
}

// Astra third-final M7: Engine destruction must drain pending retirement callbacks allocation-free even
// when the allocating collector is failing, so no grace node leaks the track/shared retirer.
static void test_cleanup_destructor_final_drain_alloc_failure() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    track_test_reset_decoder_destroy_count();
    retirer_test_fail_batch_alloc(0);
    std::weak_ptr<Track> wt;
    Engine* e = new Engine(48000, 0);
    auto t = std::make_shared<Track>(e->next_track_id(), e->shared(), 1, 0);
    t->ready.store(false, std::memory_order_release);
    wt = t;
    CHECK(e->set_track(t, 0) == XC_OK);
    t.reset();
    e->test_housekeeping_gate_arm(true);
    CHECK(e->set_track(nullptr, 0) == XC_OK);
    const bool hk_entered = e->test_housekeeping_gate_wait_entered(5000);
    CHECK(hk_entered);
    bool only_grace = false;
    if (hk_entered) {
        retirer_test_fail_batch_alloc(100000000);
        e->test_housekeeping_gate_release();
        e->test_housekeeping_gate_arm(false);
        for (int i = 0; i < 5000 && !only_grace; ++i) {
            if (wt.use_count() == 1 && e->test_wait_cleanup_idle(100)) only_grace = true;
            else std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(only_grace);
        CHECK(!wt.expired());
        CHECK(retirer_test_fail_batch_alloc_remaining() > 0);
    } else {
        e->test_housekeeping_gate_arm(false);
        e->test_housekeeping_gate_release();
    }
    const auto t0 = std::chrono::steady_clock::now();
    delete e;
    const auto elapsed_ms =
        std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
    retirer_test_fail_batch_alloc(0);
    CHECK(elapsed_ms < 5000);
    CHECK(wt.expired());
    CHECK(track_test_decoder_destroy_count() == 0);
#endif
}

// Astra M7: the handoff fallback storage must be reusable across more than kHandoffParkedSlots (16)
// last-reference allocation failures in one engine. The cleanup worker drains parked references so each weak
// reference expires without decoder-thread destruction, slots are recycled for subsequent failures, and
// shutdown remains bounded.
static void test_cleanup_handoff_alloc_failure_many_tracks() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    track_test_reset_decoder_destroy_count();
    retirer_test_fail_batch_alloc(0);
    engine_test_fail_handoff_node_alloc(0);
    engine_test_reset_handoff_node_alloc_failures();
    Engine* e = new Engine(48000, 0);
    constexpr int kTrackCount = 20;  // strictly more than kHandoffParkedSlots (16)
    std::vector<std::weak_ptr<Track>> weaks;
    weaks.reserve(kTrackCount);
    engine_test_fail_handoff_node_alloc(1000000);
    bool setup_ok = true;
    for (int i = 0; i < kTrackCount && setup_ok; ++i) {
        auto t = std::make_shared<Track>(e->next_track_id(), e->shared(), 1, 0);
        t->ready.store(false, std::memory_order_release);
        std::weak_ptr<Track> wt = t;
        e->test_worker_gate_arm(true);
        CHECK(e->set_next(t) == XC_OK);
        t.reset();  // held_ and the paused next-decoder snapshot retain it
        const bool worker_entered = e->test_wait_worker_gate_entered(3000);
        CHECK(worker_entered);
        e->test_housekeeping_gate_arm(true);
        CHECK(e->set_next(nullptr) == XC_OK);
        const bool hk_entered = e->test_housekeeping_gate_wait_entered(5000);
        CHECK(hk_entered);
        if (!worker_entered || !hk_entered) {
            e->test_housekeeping_gate_arm(false);
            e->test_housekeeping_gate_release();
            e->test_worker_gate_arm(false);
            setup_ok = false;
            break;
        }
        e->shared()->retirer.collect(&e->shared()->gen);
        CHECK(e->test_wait_cleanup_idle(3000));
        e->test_housekeeping_gate_release();
        e->test_housekeeping_gate_arm(false);
        bool only_worker = false;
        for (int k = 0; k < 5000 && !only_worker; ++k) {
            if (wt.use_count() == 1 && e->test_wait_cleanup_idle(100)) only_worker = true;
            else std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(only_worker);
        CHECK(!wt.expired());
        if (!only_worker) {
            e->test_worker_gate_arm(false);
            setup_ok = false;
            break;
        }
        e->test_worker_gate_arm(false);  // resume the next decoder into the failing handoff
        bool expired = false;
        for (int k = 0; k < 5000 && !expired; ++k) {
            if (wt.expired() && e->test_wait_cleanup_idle(100)) expired = true;
            else std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(expired);
        CHECK(track_test_decoder_destroy_count() == 0);
        weaks.push_back(wt);
        if (!expired) {
            setup_ok = false;
            break;
        }
    }
    CHECK(setup_ok);
    CHECK(static_cast<int>(weaks.size()) == kTrackCount);
    // Every track exhausted the 64-attempt handoff allocation budget, including tracks past slot 16.
    CHECK(engine_test_handoff_node_alloc_failures() >= kTrackCount * 64);
    for (const auto& wt : weaks) CHECK(wt.expired());
    const auto t0 = std::chrono::steady_clock::now();
    delete e;
    const auto elapsed_ms =
        std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
    engine_test_fail_handoff_node_alloc(0);
    CHECK(elapsed_ms < 5000);
    for (const auto& wt : weaks) CHECK(wt.expired());
    CHECK(track_test_decoder_destroy_count() == 0);
#endif
}

// Astra third-final M7: persistent handoff cleanup-node allocation failure must not spin decoder workers
// during Engine joins; the reference is parked in preallocated fallback storage, shutdown stays bounded
// and the track expires when the control thread clears it.
static void test_cleanup_handoff_alloc_failure_shutdown() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    track_test_reset_decoder_destroy_count();
    retirer_test_fail_batch_alloc(0);
    engine_test_fail_handoff_node_alloc(0);
    engine_test_reset_handoff_node_alloc_failures();
    std::weak_ptr<Track> wt;
    Engine* e = new Engine(48000, 0);
    auto t = std::make_shared<Track>(e->next_track_id(), e->shared(), 1, 0);
    t->ready.store(false, std::memory_order_release);
    wt = t;
    e->test_worker_gate_arm(true);
    CHECK(e->set_next(t) == XC_OK);
    t.reset();
    const bool worker_entered = e->test_wait_worker_gate_entered(3000);
    CHECK(worker_entered);
    e->test_housekeeping_gate_arm(true);
    CHECK(e->set_next(nullptr) == XC_OK);
    const bool hk_entered = e->test_housekeeping_gate_wait_entered(5000);
    CHECK(hk_entered);
    if (worker_entered && hk_entered) {
        e->shared()->retirer.collect(&e->shared()->gen);
        CHECK(e->test_wait_cleanup_idle(3000));
        e->test_housekeeping_gate_release();
        e->test_housekeeping_gate_arm(false);
        bool only_worker = false;
        for (int i = 0; i < 5000 && !only_worker; ++i) {
            if (wt.use_count() == 1 && e->test_wait_cleanup_idle(100)) only_worker = true;
            else std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(only_worker);
        if (only_worker) {
            CHECK(!wt.expired());
            CHECK(track_test_decoder_destroy_count() == 0);
            engine_test_fail_handoff_node_alloc(1000000);
            e->test_worker_gate_arm(false);  // resume the next decoder into failing handoff
            bool failed_seen = false;
            for (int i = 0; i < 3000 && !failed_seen; ++i) {
                failed_seen = engine_test_handoff_node_alloc_failures() > 0;
                if (!failed_seen) std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            CHECK(failed_seen);
            std::atomic<bool> destroyed{false};
            std::thread destroyer([&] {
                delete e;
                destroyed.store(true, std::memory_order_release);
            });
            bool done = false;
            for (int i = 0; i < 3000; ++i) {
                if (destroyed.load(std::memory_order_acquire)) {
                    done = true;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            if (!done) engine_test_fail_handoff_node_alloc(0);  // let a spinning regression finish
            destroyer.join();
            engine_test_fail_handoff_node_alloc(0);
            CHECK(done);
            CHECK(engine_test_handoff_node_alloc_failures() > 0);
            CHECK(wt.expired());
            CHECK(track_test_decoder_destroy_count() == 0);
            e = nullptr;
        } else {
            delete e;
            e = nullptr;
        }
    } else {
        e->test_housekeeping_gate_arm(false);
        e->test_housekeeping_gate_release();
        e->test_worker_gate_arm(false);
        delete e;
        e = nullptr;
    }
    engine_test_fail_handoff_node_alloc(0);
    CHECK(track_test_decoder_destroy_count() == 0);
#endif
}

#if defined(_WIN32)
static bool wide_env(const wchar_t* name, std::wstring* out) {
    DWORD n = GetEnvironmentVariableW(name, nullptr, 0);
    if (n == 0) return false;
    std::vector<wchar_t> buf(static_cast<size_t>(n) + 1, 0);
    DWORD got = GetEnvironmentVariableW(name, buf.data(), static_cast<DWORD>(buf.size()));
    if (got == 0 || got >= buf.size()) return false;
    out->assign(buf.data(), got);
    return true;
}

static bool fixture_dir_ready(const std::wstring& dir) {
    HANDLE h = CreateFileW(dir.c_str(), FILE_READ_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                           nullptr, OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
    if (h == INVALID_HANDLE_VALUE) return false;
    BY_HANDLE_FILE_INFORMATION info{};
    const bool info_ok = GetFileInformationByHandle(h, &info) != 0;
    CloseHandle(h);
    if (!info_ok || !(info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) ||
        (info.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT)) {
        return false;
    }
    std::wstring pattern = dir + L"\\*";
    WIN32_FIND_DATAW fd{};
    HANDLE fh = FindFirstFileW(pattern.c_str(), &fd);
    if (fh == INVALID_HANDLE_VALUE) {
        // Empty directory: only ERROR_FILE_NOT_FOUND is acceptable; any enumeration error fails closed.
        return GetLastError() == ERROR_FILE_NOT_FOUND;
    }
    bool empty = true;
    for (;;) {
        if (wcscmp(fd.cFileName, L".") != 0 && wcscmp(fd.cFileName, L"..") != 0) {
            empty = false;
            break;
        }
        if (!FindNextFileW(fh, &fd)) {
            const DWORD err = GetLastError();
            FindClose(fh);
            return empty && err == ERROR_NO_MORE_FILES;
        }
    }
    FindClose(fh);
    return false;
}

static bool write_fixture_file(const std::wstring& dir, const wchar_t* name, const std::vector<uint8_t>& bytes) {
    if (bytes.empty()) return false;
    std::wstring path = dir + L"\\" + name;
    HANDLE h = CreateFileW(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return false;
    size_t off = 0;
    bool ok = true;
    while (off < bytes.size()) {
        DWORD chunk = static_cast<DWORD>(std::min<size_t>(bytes.size() - off, 1u << 20));
        DWORD written = 0;
        if (!WriteFile(h, bytes.data() + off, chunk, &written, nullptr) || written != chunk) {
            ok = false;
            break;
        }
        off += written;
    }
    if (!CloseHandle(h)) ok = false;
    return ok;
}

// Test-only fixture writer controlled by XMUSIC_TEST_MEDIA_DIR (wide APIs; Unicode roots supported).
static bool write_test_media_dir(const std::wstring& dir) {
    using namespace testmedia;
    if (!fixture_dir_ready(dir)) return false;
    // WebM fixtures do not depend on Media Foundation.
    if (!write_fixture_file(dir, L"tone_opus.webm", probe_webm(false, false, false))) return false;
    {
        std::vector<uint8_t> corrupt = probe_webm(false, true, true);
        // Corrupt the Segment element ID so the container/header is invalid for both native and legacy paths.
        for (size_t i = 0; i + 4 <= corrupt.size(); ++i) {
            if (corrupt[i] == 0x18 && corrupt[i + 1] == 0x53 && corrupt[i + 2] == 0x80 &&
                corrupt[i + 3] == 0x67) {
                corrupt[i + 3] = 0x66;
                break;
            }
        }
        if (!write_fixture_file(dir, L"corrupt_opus.webm", corrupt)) return false;
    }
    if (!write_fixture_file(dir, L"video_opus.webm", probe_webm(true, false, false))) return false;
    if (!write_fixture_file(dir, L"tone_48_stereo.webm", tone_webm())) return false;
    // W3-G local decoder fixtures (deterministic non-silent MP3/Vorbis; available without MF). The
    // ffmpeg/libvorbis-derived tone fixtures replace the earlier synthetic silent MP3/Vorbis positive cases.
    {
        auto wav_pcm = localmedia::gen_pcm(1, 44100, 44100);
        if (!write_fixture_file(dir, L"tone_44_mono.wav",
                                localmedia::build_wav(wav_pcm.data(), 1, 44100, 44100, 16, 1)))
            return false;
        auto flac_pcm = localmedia::gen_pcm(1, 44100, 44100);
        if (!write_fixture_file(dir, L"tone_44_mono_24.flac",
                                localmedia::build_flac(flac_pcm.data(), 1, 44100, 44100, 24)))
            return false;
        if (!write_fixture_file(dir, L"tone_44_mono.mp3",
                                std::vector<uint8_t>(localmedia::kMp3Tone44Mono,
                                                     localmedia::kMp3Tone44Mono + localmedia::kMp3Tone44MonoSize)))
            return false;
        if (!write_fixture_file(dir, L"tone_48_stereo.mp3",
                                std::vector<uint8_t>(localmedia::kMp3Tone48Stereo,
                                                     localmedia::kMp3Tone48Stereo + localmedia::kMp3Tone48StereoSize)))
            return false;
        std::vector<std::vector<uint8_t>> adts_aus(16, testmedia::silent_lc_stereo_au());
        if (!write_fixture_file(dir, L"silent_44_stereo.aac",
                                localmedia::build_adts(adts_aus, 44100, 2, false)))
            return false;
        localmedia::OpusFixture opus =
            localmedia::build_ogg_opus(2, 312, 0, 20, 1, 0, false, 0x61626364u, 96000.0);
        if (opus.bytes.empty() || !write_fixture_file(dir, L"tone_48_stereo.ogg", opus.bytes)) return false;
        if (!write_fixture_file(dir, L"tone_44_mono.ogg",
                                std::vector<uint8_t>(localmedia::kVorbisTone44Mono,
                                                     localmedia::kVorbisTone44Mono + localmedia::kVorbisTone44MonoSize)))
            return false;
        if (!write_fixture_file(dir, L"tone_48_stereo_vorbis.ogg",
                                std::vector<uint8_t>(localmedia::kVorbisTone48Stereo,
                                                     localmedia::kVorbisTone48Stereo +
                                                         localmedia::kVorbisTone48StereoSize)))
            return false;
    }
    // R19 stale-legacy regression fixtures: delayed first packet, header-valid damaged payload, silent valid.
    if (!write_fixture_file(dir, L"delayed_opus.webm", probe_webm_extra(0))) return false;
    if (!write_fixture_file(dir, L"header_damaged_opus.webm", probe_webm_extra(1))) return false;
    if (!write_fixture_file(dir, L"silent_opus.webm", probe_webm_extra(2))) return false;
    if (!write_fixture_file(dir, L"noinfo_opus.webm", probe_webm_extra(6))) return false;
    RealFixtures& rf = real_fixtures();
    if (!rf.ok) {
        if (full_rig_required()) {
            std::printf("FAIL full-rig requires Windows AAC encoder fixture pairs\n");
            return false;
        }
        std::printf("SKIP real-LC MP4 fixtures: Windows AAC encoder unavailable\n");
        return true;
    }
    Mp4Options prog;
    Mp4Options frag;
    frag.fragmented = true;
    frag.with_sidx = true;
    frag.split_truns = true;
    if (!write_fixture_file(dir, L"tone_48_stereo.mp4", build_mp4(rf.f48_2, prog))) return false;
    if (!write_fixture_file(dir, L"tone_44_stereo.mp4", build_mp4(rf.f44_2, prog))) return false;
    if (!write_fixture_file(dir, L"frag_48_stereo.mp4", build_mp4(rf.f48_2, frag))) return false;
    Mp4Options frag_no_sidx;
    frag_no_sidx.fragmented = true;
    frag_no_sidx.with_sidx = false;
    if (!write_fixture_file(dir, L"frag_48_nosidx.mp4", build_mp4(rf.f48_2, frag_no_sidx))) return false;
    return true;
}
#endif
int main() {
    std::setvbuf(stdout, nullptr, _IONBF, 0);
    std::setvbuf(stderr, nullptr, _IONBF, 0);
#if defined(_WIN32)
    {
        std::wstring media_dir;
        if (wide_env(L"XMUSIC_TEST_MEDIA_DIR", &media_dir) && !media_dir.empty()) {
            if (!write_test_media_dir(media_dir)) {
                std::printf("FAILED to write XMUSIC_TEST_MEDIA_DIR fixtures\n");
                return 1;
            }
            if (!verify_required_capabilities("fixture writer")) {
                std::printf("FAILED required-rig decoder acceptance in fixture-writer mode\n");
                return 1;
            }
            return 0;
        }
    }
#endif
    // Keep test renders deterministic: Engine::play() must not open a real output device whose callback would race
    // the manual render() calls in test_xf_track_lifetime / test_mixer_rules / test_host_handoff.
#ifdef _WIN32
    _putenv_s("XCORE_TEST_NO_DEVICE", "1");
#else
    setenv("XCORE_TEST_NO_DEVICE", "1", 1);
#endif
    std::printf("RUN test_requirement_flag_semantics\n"); std::fflush(stdout); test_requirement_flag_semantics();
    std::printf("RUN test_intervals\n"); std::fflush(stdout); test_intervals();
    std::printf("RUN test_bytestore\n"); std::fflush(stdout); test_bytestore();
    std::printf("RUN test_pcmstore\n"); std::fflush(stdout); test_pcmstore();
    std::printf("RUN test_pcmstore_immutable_blocks\n"); std::fflush(stdout); test_pcmstore_immutable_blocks();
    std::printf("RUN test_xf_track_lifetime\n"); std::fflush(stdout); test_xf_track_lifetime();
    std::printf("RUN test_webm\n"); std::fflush(stdout); test_webm();
    std::printf("RUN test_track_seek\n"); std::fflush(stdout); test_track_seek();
    std::printf("RUN test_mid_cluster_lag\n"); std::fflush(stdout); test_mid_cluster_lag();
    std::printf("RUN test_evicted_bytes_refetch\n"); std::fflush(stdout); test_evicted_bytes_refetch();
    std::printf("RUN test_host_track\n"); std::fflush(stdout); test_host_track();
    std::printf("RUN test_mixer_rules\n"); std::fflush(stdout); test_mixer_rules();
    std::printf("RUN test_tap_capture\n"); std::fflush(stdout); test_tap_capture();
    std::printf("RUN test_tap_concurrent_restart\n"); std::fflush(stdout); test_tap_concurrent_restart();
    std::printf("RUN test_device_notification_suppresses_deliberate_stop\n"); std::fflush(stdout); test_device_notification_suppresses_deliberate_stop();
    std::printf("RUN test_host_handoff\n"); std::fflush(stdout); test_host_handoff();
    std::printf("RUN test_eq_fir_flat_and_gain_accuracy\n"); std::fflush(stdout); test_eq_fir_flat_and_gain_accuracy();
    std::printf("RUN test_eq_fir_crossfade_no_click\n"); std::fflush(stdout); test_eq_fir_crossfade_no_click();
    std::printf("RUN test_eq_fir_rejects_invalid_taps\n"); std::fflush(stdout); test_eq_fir_rejects_invalid_taps();
    std::printf("RUN test_silent_watchdog_reopens_and_caps\n"); std::fflush(stdout); test_silent_watchdog_reopens_and_caps();
    std::printf("RUN test_wasapi_latency_formula_and_cache\n"); std::fflush(stdout); test_wasapi_latency_formula_and_cache();
    std::printf("RUN test_silent_watchdog_blocked_callback_cap_and_retry\n"); std::fflush(stdout); test_silent_watchdog_blocked_callback_cap_and_retry();
    std::printf("RUN test_eq_generation_seek_no_stale\n"); std::fflush(stdout); test_eq_generation_seek_no_stale();
    std::printf("RUN test_eq_live_toggle_handoff\n"); std::fflush(stdout); test_eq_live_toggle_handoff();
    std::printf("RUN test_eq_rapid_toggle_race\n"); std::fflush(stdout); test_eq_rapid_toggle_race();
    std::printf("RUN test_output_device_change_rollback\n"); std::fflush(stdout); test_output_device_change_rollback();
    std::printf("RUN test_engine_create_destroy_repeated\n"); std::fflush(stdout); test_engine_create_destroy_repeated();
    std::printf("RUN test_engine_partial_start_rollback\n"); std::fflush(stdout); test_engine_partial_start_rollback();
    std::printf("RUN test_cleanup_final_destructor_handoff\n"); std::fflush(stdout); test_cleanup_final_destructor_handoff();
    std::printf("RUN test_cleanup_worker_handoff_transfer\n"); std::fflush(stdout); test_cleanup_worker_handoff_transfer();
    std::printf("RUN test_cleanup_worker_collect_alloc_failure\n"); std::fflush(stdout); test_cleanup_worker_collect_alloc_failure();
    std::printf("RUN test_cleanup_destructor_final_drain_alloc_failure\n"); std::fflush(stdout); test_cleanup_destructor_final_drain_alloc_failure();
    std::printf("RUN test_cleanup_handoff_alloc_failure_shutdown\n"); std::fflush(stdout); test_cleanup_handoff_alloc_failure_shutdown();
    std::printf("RUN test_cleanup_handoff_alloc_failure_many_tracks\n"); std::fflush(stdout); test_cleanup_handoff_alloc_failure_many_tracks();
    std::printf("RUN test_pcm_reclaim_callback_sync\n"); std::fflush(stdout); test_pcm_reclaim_callback_sync();
    std::printf("RUN test_track_cancel_generation_reorder\n"); std::fflush(stdout); test_track_cancel_generation_reorder();
    std::printf("RUN test_running_seek_render_barrier\n"); std::fflush(stdout); test_running_seek_render_barrier();
    std::printf("RUN test_next_eviction_completion_gate\n"); std::fflush(stdout); test_next_eviction_completion_gate();
    std::printf("RUN test_sparse_next_eviction_snapshot\n"); std::fflush(stdout); test_sparse_next_eviction_snapshot();
    std::printf("RUN test_neon_native_final\n"); std::fflush(stdout); test_neon_native_final();
    std::printf("RUN test_queued_seek_assignment_identity\n"); std::fflush(stdout); test_queued_seek_assignment_identity();
    std::printf("RUN test_callback_generation_no_rollback\n"); std::fflush(stdout); test_callback_generation_no_rollback();
    std::printf("RUN test_stopped_seek_readiness_query\n"); std::fflush(stdout); test_stopped_seek_readiness_query();
    std::printf("RUN test_pcm_readiness_page_replacement\n"); std::fflush(stdout); test_pcm_readiness_page_replacement();
    std::printf("RUN test_resampler_evidence\n"); std::fflush(stdout); test_resampler_evidence();
    std::printf("RUN test_mp4_progressive_ranges\n"); std::fflush(stdout); test_mp4_progressive_ranges();
    std::printf("RUN test_mp4_fragment_ranges\n"); std::fflush(stdout); test_mp4_fragment_ranges();
    std::printf("RUN test_mp4_invalid_tables\n"); std::fflush(stdout); test_mp4_invalid_tables();
    std::printf("RUN test_engine_foreign_tracks\n"); std::fflush(stdout); test_engine_foreign_tracks();
    std::printf("RUN test_w3a_fix2_parser\n"); std::fflush(stdout); test_w3a_fix2_parser();
    std::printf("RUN test_w3a_fix3_track\n"); std::fflush(stdout); test_w3a_fix3_track();
    std::printf("RUN test_w3a_fix3_parser\n"); std::fflush(stdout); test_w3a_fix3_parser();
    std::printf("RUN test_w3a_fix4_parser\n"); std::fflush(stdout); test_w3a_fix4_parser();
    std::printf("RUN test_w3a_fix4_track\n"); std::fflush(stdout); test_w3a_fix4_track();
    std::printf("RUN test_w3a_fix6_parser\n"); std::fflush(stdout); test_w3a_fix6_parser();
    std::printf("RUN test_w3a_fix6_webm\n"); std::fflush(stdout); test_w3a_fix6_webm();
    std::printf("RUN test_w3a_fix7_lacing\n"); std::fflush(stdout); test_w3a_fix7_lacing();
    std::printf("RUN test_w3a_fix8_review\n"); std::fflush(stdout); test_w3a_fix8_review();
#if defined(_WIN32)
    std::printf("RUN test_cached_probe_short_path_aliases\n"); std::fflush(stdout); test_cached_probe_short_path_aliases();
    std::printf("RUN test_cached_probe_path_race_hooks\n"); std::fflush(stdout); test_cached_probe_path_race_hooks();
#endif
    std::printf("RUN test_mp4_fragment_integrity\n"); std::fflush(stdout); test_mp4_fragment_integrity();
    std::printf("RUN test_mp4_sparse_co64\n"); std::fflush(stdout); test_mp4_sparse_co64();
    std::printf("RUN test_media_probe_native\n"); std::fflush(stdout); test_media_probe_native();
    std::printf("RUN test_w3a_fix4_webm_probe\n"); std::fflush(stdout); test_w3a_fix4_webm_probe();
    std::printf("RUN test_mf_unavailable\n"); std::fflush(stdout); test_mf_unavailable();
    std::printf("RUN test_aac_seek_and_drain\n"); std::fflush(stdout); test_aac_seek_and_drain();
    std::printf("RUN test_w3a_fix3_decode\n"); std::fflush(stdout); test_w3a_fix3_decode();
    std::printf("RUN test_w3a_fix4_decode\n"); std::fflush(stdout); test_w3a_fix4_decode();
    std::printf("RUN test_aac_decode_only_silence\n"); std::fflush(stdout); test_aac_decode_only_silence();
    std::printf("RUN test_aac_long_edit_preload\n"); std::fflush(stdout); test_aac_long_edit_preload();
    std::printf("RUN test_aac_unproven_duration\n"); std::fflush(stdout); test_aac_unproven_duration();
    std::printf("RUN test_aac_fix2_decode\n"); std::fflush(stdout); test_aac_fix2_decode();
    std::printf("RUN test_aac_mf_protocol\n"); std::fflush(stdout); test_aac_mf_protocol();
    std::printf("RUN test_opus_aac_handoff\n"); std::fflush(stdout); test_opus_aac_handoff();
    std::printf("RUN test_mf_lifecycle_50\n"); std::fflush(stdout); test_mf_lifecycle_50();
    std::printf("RUN test_local_wav_flac_mp3\n"); std::fflush(stdout); test_local_wav_flac_mp3();
    std::printf("RUN test_local_adts_index\n"); std::fflush(stdout); test_local_adts_index();
    std::printf("RUN test_ogg_opus_timeline\n"); std::fflush(stdout); test_ogg_opus_timeline();
    std::printf("RUN test_ogg_vorbis_gate\n"); std::fflush(stdout); test_ogg_vorbis_gate();
    std::printf("RUN test_local_handoff_and_delete\n"); std::fflush(stdout); test_local_handoff_and_delete();
    std::printf("%s (%d failures) skipped_suites=%d\n", failures ? "FAILED" : "OK", failures, skipped_suites);
    return failures ? 1 : 0;
}
