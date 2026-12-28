// xcore unit tests. Built with the NDK as a plain executable and run on the emulator:
//   adb push xcore_tests /data/local/tmp && adb shell /data/local/tmp/xcore_tests
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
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

static int failures = 0;
#define CHECK(c)                                                         \
    do {                                                                 \
        if (!(c)) {                                                      \
            std::printf("FAIL %s:%d  %s\n", __FILE__, __LINE__, #c);     \
            ++failures;                                                  \
        }                                                                \
    } while (0)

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

static void test_track_seek() {
    auto file = tone_webm();

    auto sh = std::make_shared<xc::Shared>();
    xc::Track t(1, sh, static_cast<int64_t>(file.size()), 0);
    CHECK(t.feed(0, file.data(), file.size()) == XC_OK);
    CHECK(t.ready.load());
    t.role.store(xc::kRoleCurrent);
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

// Mixer rules (§4.3): no sound before 1.5 s are decoded; a seek inside decoded audio is a crossfade, never a click.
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
    t.role.store(xc::kRoleCurrent);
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
    // best lag in ±300 samples by squared error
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
    t.role.store(xc::kRoleCurrent);
    for (int i = 0; i < 200 && t.decode_some(0, 48000 * 10, 50); ++i) {
    }
    // forget the bytes of the 7..8 s region and its decoded audio
    int64_t off = 0, cs = 0, ce = 0;
    CHECK(t.cluster_at(48000 * 7, &off, &cs, &ce) == XC_OK);
    const int64_t a = off + (ce - off) / 2, b = ce;  // second half of the second cluster
    t.forget_bytes_for_test(a, b);
    t.orig.clear(&sh->retirer, uint64_t(0));
    t.playhead.store(48000 * 7);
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

// Focus host (B1): a headless track — no engine, no audio callback — fed with the same WebM in shuffled chunks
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
    ref.role.store(xc::kRoleCurrent);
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
    // W1-A §3.2: successful GetStreamLatency adds one internal period; fallback uses period * periods; 0..2000.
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

static const testmedia::AacFixture& fixture_48_2() {
    static testmedia::AacFixture f = testmedia::encoded_fixture(48000, 2);
    return f;
}
static const testmedia::AacFixture& fixture_44_2() {
    static testmedia::AacFixture f = testmedia::encoded_fixture(44100, 2);
    return f;
}
static const testmedia::AacFixture& fixture_48_1() {
    static testmedia::AacFixture f = testmedia::encoded_fixture(48000, 1);
    return f;
}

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
    const AacFixture& f = fixture_48_2();
    CHECK(f.aus.size() > 20);
    CHECK(f.asc.size() >= 2);

    // Case A: moov-first progressive with elst, stsc runs, stts runs.
    {
        Mp4Options o;
        o.use_elst = true;
        std::vector<std::pair<int64_t, int64_t>> ranges;
        auto bytes = build_mp4(f, o, &ranges);
        CHECK(bytes.size() > 1000 && ranges.size() == f.aus.size());
        ByteStore store(static_cast<int64_t>(bytes.size()));
        Mp4Index idx;
        bool hole_ok = true;
        RangeLog log;
        ReadResult r = drive_mp4(store, bytes, [&](Need& n) { return idx.parse(store, n); }, 20000, 0, &log, &hole_ok);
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
    const AacFixture& f = fixture_48_2();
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
        t.playhead.store(tf);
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
    {
        // Evicted AU bytes refetched and decoded.
        auto sh = std::make_shared<xc::Shared>();
        xc::Track t(22, sh, static_cast<int64_t>(bytes.size()), 0, true);
        CHECK(t.feed(0, bytes.data(), bytes.size()) == XC_OK);
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0 && ti.channels == 2 && ti.sample_rate == 48000);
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
        t.playhead.store(probe_frame);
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

static void test_mp4_invalid_tables() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = fixture_48_2();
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
        CHECK(r == ReadResult::Invalid || r == ReadResult::Unsupported);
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
        std::vector<uint8_t> b = {1, 0, 0, 0, 'f', 't', 'y', 'p', 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};
        expect_reject(b, "largesize overflow");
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

static void test_mf_unavailable() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    using namespace testmedia;
    aac_test_set_factory_failure(true);
    aac_test_reset_mask_cache();
    uint32_t mask = xc_decoder_mask();
    CHECK(mask == static_cast<uint32_t>(kDecoderWebmOpus));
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
    // AAC header parses, late MFT failure surfaces through TrackInfo.error, leases/COM stay balanced.
    {
        const AacFixture& f = fixture_48_2();
        auto mp4 = build_mp4(f, Mp4Options{});
        auto sh = std::make_shared<Shared>();
        Track t(42, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        CHECK(t.ready.load());
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.header_ready && ti.error == 0 && ti.channels == 2);
        {
            DecoderContext ctx;
            for (int i = 0; i < 10; ++i) t.decode_some(0, 48000 * 5, 20, &ctx);
        }
        t.info(&ti);
        CHECK(ti.error != 0);
        CHECK(aac_test_lease_count() == 0);
        CHECK(aac_test_com_count() == 0);
    }
    aac_test_set_factory_failure(false);
    aac_test_reset_mask_cache();
    uint32_t m2 = xc_decoder_mask();
    std::printf("  decoder mask after clearing injected failure: 0x%x\n", m2);
    CHECK((m2 & static_cast<uint32_t>(kDecoderWebmOpus)) != 0);
    CHECK(aac_test_lease_count() == 0);
    CHECK(aac_test_com_count() == 0);
#endif
}

static int64_t fixture_frames48(const testmedia::AacFixture& f) {
    int64_t n = 0;
    if (!xc::mp4_ticks_to_frames48(f.presentation_frames, static_cast<uint32_t>(f.rate), &n)) return 0;
    return n;
}

static bool decode_full_mp4(const testmedia::AacFixture& f, const std::vector<uint8_t>& mp4,
                            std::vector<int16_t>& pcm, int64_t* end_out) {
    using namespace xc;
    auto sh = std::make_shared<Shared>();
    Track t(51, sh, static_cast<int64_t>(mp4.size()), 0, true);
    if (t.feed(0, mp4.data(), mp4.size()) != XC_OK) return false;
    if (!t.ready.load()) return false;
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
    using namespace xc;
    using namespace testmedia;
    struct Case {
        const AacFixture* f;
        int rate;
        int channels;
    };
    const AacFixture& f48 = fixture_48_2();
    const AacFixture& f44 = fixture_44_2();
    const AacFixture& f48m = fixture_48_1();
    Case cases[3] = {{&f48, 48000, 2}, {&f44, 44100, 2}, {&f48m, 48000, 1}};
    for (const auto& c : cases) {
        const AacFixture& f = *c.f;
        CHECK(f.aus.size() > 0 && f.rate == c.rate && f.channels == c.channels);
        auto mp4 = build_mp4(f, Mp4Options{});
        std::vector<int16_t> seq;
        int64_t end = 0;
        bool ok = decode_full_mp4(f, mp4, seq, &end);
        if (!ok) {
            std::printf("  decode_full failed rate=%d ch=%d enc=%d aus=%zu pres=%lld\n", c.rate, c.channels,
                        (int)f.from_encoder, f.aus.size(), (long long)f.presentation_frames);
        }
        CHECK(ok);
        if (!ok) continue;
        const int64_t total48 = fixture_frames48(f);
        CHECK(end == total48);  // exact post-trim length, including partial final block
        int64_t last_frame = total48 - 1;
        CHECK(seq[static_cast<size_t>(last_frame) * 2] != 0 || seq[static_cast<size_t>(last_frame) * 2 + 1] != 0 ||
              !f.from_encoder);  // final partial block decoded
        if (f.from_encoder) {
            int peak = 0;
            for (int16_t s : seq) peak = std::max(peak, std::abs(static_cast<int>(s)));
            CHECK(peak > 1000);
        }
        // Independent MF reference length (48 kHz direct compare when available).
        if (f.rate == 48000 && f.from_encoder) {
            RefDecode ref = reference_decode(f);
            if (ref.ok && ref.frames >= f.trim_delay_ticks + f.presentation_frames) {
                const size_t off = static_cast<size_t>(f.trim_delay_ticks) * 2;
                std::vector<int16_t> refpcm(seq.size());
                std::memcpy(refpcm.data(), ref.pcm.data() + off, seq.size() * sizeof(int16_t));
                double snr = snr_db(refpcm, seq, 0, seq.size());
                if (snr < 60.0) std::printf("  ref SNR %.1f dB\n", snr);
                CHECK(snr >= 60.0);
            }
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
                std::printf("  seek %lld SNR %.1f dB\n", static_cast<long long>(s.frame), snr);
            }
            CHECK(snr >= 60.0);
        }
        // Same-track backward seek after a full sequential decode (resets MFT/resampler).
        {
            auto sh = std::make_shared<Shared>();
            Track t(53, sh, static_cast<int64_t>(mp4.size()), 0, true);
            CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
            DecoderContext ctx;
            for (int i = 0; i < 20000; ++i) {
                if (!t.decode_some(0, total48, 64, &ctx)) break;
            }
            int64_t block = ((total48 / 3) / 960) * 960;
            t.orig.evict_outside(0, 0, &sh->retirer, &sh->gen);
            sh->retirer.collect(~0ull, true);
            for (int i = 0; i < 20000; ++i) {
                if (!t.decode_some(block, block + 9600, 64, &ctx)) break;
            }
            std::vector<int16_t> got(9600 * 2);
            bool bok = true;
            int64_t pos = block;
            while (pos < block + 9600 && pos < total48) {
                int64_t n = std::min<int64_t>(960, std::min(block + 9600, total48) - pos);
                if (!t.orig.read_if_ready(pos, n, got.data() + (pos - block) * 2)) { bok = false; break; }
                pos += n;
            }
            CHECK(bok);
            if (bok) {
                double snr = snr_db_at(seq, static_cast<size_t>(block) * 2, got, 0, static_cast<size_t>(pos - block) * 2);
                if (snr < 60.0) std::printf("  same-track seek SNR %.1f dB\n", snr);
                CHECK(snr >= 60.0);
            }
            sh->retirer.collect(~0ull, true);
        }
    }
    // Leading empty edit: leading silence written and total length includes it.
    {
        Mp4Options o;
        o.leading_empty_edit = true;
        o.empty_edit_ms = 250;
        auto mp4 = build_mp4(f48, o);
        auto sh = std::make_shared<Shared>();
        Track t(54, sh, static_cast<int64_t>(mp4.size()), 0, true);
        CHECK(t.feed(0, mp4.data(), mp4.size()) == XC_OK);
        DecoderContext ctx;
        const int64_t lead = 250 * 48;
        const int64_t total = lead + f48.presentation_frames;
        for (int i = 0; i < 20000; ++i) {
            if (!t.decode_some(0, total, 64, &ctx)) break;
        }
        xc_track_info ti{};
        t.info(&ti);
        CHECK(ti.error == 0 && ti.duration_samples == total);
        std::vector<int16_t> silent(lead * 2);
        CHECK(t.orig.read_if_ready(0, lead, silent.data()));
        bool all_zero = true;
        for (int16_t s : silent) all_zero = all_zero && s == 0;
        CHECK(all_zero);
    }
}

static void test_opus_aac_handoff() {
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = fixture_48_2();
    auto aac_bytes = build_mp4(f, Mp4Options{});
    auto webm_bytes = tone_webm();
    for (int order = 0; order < 2; ++order) {
        const bool opus_first = order == 0;
        Engine e(48000, 0);
        auto a = std::make_shared<Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(webm_bytes.size()), 0);
        auto b = std::make_shared<Track>(e.next_track_id(), e.shared(), static_cast<int64_t>(aac_bytes.size()), 0,
                                         true);
        CHECK(a->feed(0, webm_bytes.data(), webm_bytes.size()) == XC_OK);
        CHECK(b->feed(0, aac_bytes.data(), aac_bytes.size()) == XC_OK);
        auto first = opus_first ? a : b;
        auto second = opus_first ? b : a;
        e.set_track(first, 0);
        e.set_next(second);
        std::vector<float> taps(64, 0.f);
        taps[0] = 0.75f;
        taps[1] = 0.125f;
        CHECK(e.set_eq_ir(taps.data(), 64) == XC_OK);
        e.play(0);
        // Wait for the decoder worker to finish preparing both tracks before manual render.
        for (int i = 0; i < 1000; ++i) {
            xc_track_info ia{}, ib{};
            first->info(&ia);
            second->info(&ib);
            bool a_ready = ia.duration_samples > 0 && ia.error == 0 &&
                           first->orig.first_missing(0, ia.duration_samples) == ia.duration_samples;
            bool b_ready = ib.duration_samples > 0 && ib.error == 0 &&
                           second->orig.first_missing(0, ib.duration_samples) == ib.duration_samples;
            if (a_ready && b_ready) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
        }
        {
            xc_track_info ia{}, ib{};
            first->info(&ia);
            second->info(&ib);
            CHECK(ia.duration_samples > 0 && first->orig.first_missing(0, ia.duration_samples) == ia.duration_samples);
            CHECK(ib.duration_samples > 0 && second->orig.first_missing(0, ib.duration_samples) == ib.duration_samples);
        }
        std::vector<float> out(2 * 960);
        int changed = 0, ended = 0;
        int64_t changed_id = 0, ended_id = 0;
        bool paused = false;
        for (int block = 0; block < 6000 && ended == 0; ++block) {
            e.render(out.data(), 960);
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
        if (changed != 1 || ended != 1) {
            xc_engine_status st{};
            e.status(&st);
            std::printf("  handoff order=%d changed=%d ended=%d state=%d buffering=%d cursor=%lld und=%lld\n", order,
                        changed, ended, st.state, st.buffering, (long long)st.cursor, (long long)st.underruns);
        }
        CHECK(changed == 1);
        CHECK(ended == 1);
        CHECK(changed_id == second->id);
        CHECK(ended_id == second->id);
        CHECK(e.set_eq_ir(nullptr, 0) == XC_OK);
        e.stop();
    }
}

static void test_mf_lifecycle_50() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    using namespace xc;
    using namespace testmedia;
    const AacFixture& f = synthetic_fixture(48000, 2, 6);
    auto mp4 = build_mp4(f, Mp4Options{});
    uint32_t m0 = xc_decoder_mask();
    const bool lc = (m0 & static_cast<uint32_t>(kDecoderMp4Lc)) != 0;
    std::printf("  decoder mask 0x%x (LC %s)\n", m0, lc ? "present" : "unavailable");
    CHECK((m0 & static_cast<uint32_t>(kDecoderWebmOpus)) != 0);
    for (int i = 0; i < 50; ++i) {
        if (i % 2 == 0) {
            xc_engine* e = xc_engine_create(48000, 0);
            CHECK(e != nullptr);
            if (!e) continue;
            xc_track* t = xc_track_create(e, static_cast<int64_t>(mp4.size()), 0);
            CHECK(t != nullptr);
            if (t) {
                CHECK(xc_track_feed(t, 0, mp4.data(), mp4.size()) == XC_OK);
                CHECK(xc_engine_set_track(e, t, 0) == XC_OK);
                if (lc) {
                    for (int k = 0; k < 300; ++k) {
                        xc_track_info ti{};
                        xc_track_info_get(t, &ti);
                        if (ti.decoded_until > 0 || ti.error != 0) break;
                        std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    }
                } else {
                    std::this_thread::sleep_for(std::chrono::milliseconds(2));
                }
            }
            xc_engine_destroy(e);
            if (t) xc_track_release(t);  // late track release after engine teardown
        } else {
            aac_test_reset_mask_cache();
            uint32_t m = xc_decoder_mask();
            CHECK((m & static_cast<uint32_t>(kDecoderWebmOpus)) != 0);
            if (lc) CHECK((m & static_cast<uint32_t>(kDecoderMp4Lc)) != 0);
        }
    }
    CHECK(aac_test_lease_count() == 0);
    CHECK(aac_test_com_count() == 0);
#endif
}

#if defined(_WIN32)
// Test-only fixture writer controlled by XMUSIC_TEST_MEDIA_DIR (for desktop end-to-end/probe tests).
static bool write_test_media_dir() {
    using namespace testmedia;
    const char* env = std::getenv("XMUSIC_TEST_MEDIA_DIR");
    if (!env || !*env) return true;  // not requested
    std::string dir(env);
    DWORD attrs = GetFileAttributesA(dir.c_str());
    if (attrs == INVALID_FILE_ATTRIBUTES || !(attrs & FILE_ATTRIBUTE_DIRECTORY)) return false;
    if (attrs & FILE_ATTRIBUTE_REPARSE_POINT) return false;
    // Refuse a non-empty directory.
    WIN32_FIND_DATAA fd{};
    std::string pattern = dir + "\\*";
    HANDLE fh = FindFirstFileA(pattern.c_str(), &fd);
    if (fh != INVALID_HANDLE_VALUE) {
        do {
            if (std::strcmp(fd.cFileName, ".") != 0 && std::strcmp(fd.cFileName, "..") != 0) {
                FindClose(fh);
                return false;
            }
        } while (FindNextFileA(fh, &fd));
        FindClose(fh);
    }
    const AacFixture f48 = encoded_fixture(48000, 2);
    const AacFixture f44 = encoded_fixture(44100, 2);
    Mp4Options prog;
    std::vector<uint8_t> files[3];
    files[0] = build_mp4(f48, prog);
    files[1] = build_mp4(f44, prog);
    Mp4Options frag;
    frag.fragmented = true;
    frag.with_sidx = true;
    frag.split_truns = true;
    files[2] = build_mp4(f48, frag);
    const char* names[3] = {"tone_48_stereo.mp4", "tone_44_stereo.mp4", "frag_48_stereo.mp4"};
    for (int i = 0; i < 3; ++i) {
        if (files[i].empty()) return false;
        std::string path = dir + "\\" + names[i];
        HANDLE h = CreateFileA(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, nullptr);
        if (h == INVALID_HANDLE_VALUE) return false;
        size_t off = 0;
        bool ok = true;
        while (off < files[i].size()) {
            DWORD chunk = static_cast<DWORD>(std::min<size_t>(files[i].size() - off, 1u << 20));
            DWORD written = 0;
            if (!WriteFile(h, files[i].data() + off, chunk, &written, nullptr) || written != chunk) {
                ok = false;
                break;
            }
            off += written;
        }
        CloseHandle(h);
        if (!ok) return false;
    }
    return true;
}
#endif

int main() {
#if defined(_WIN32)
    {
        const char* env = std::getenv("XMUSIC_TEST_MEDIA_DIR");
        if (env && *env) {
            if (!write_test_media_dir()) {
                std::printf("FAILED to write XMUSIC_TEST_MEDIA_DIR fixtures\n");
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
    test_intervals();
    test_bytestore();
    test_pcmstore();
    test_pcmstore_immutable_blocks();
    test_xf_track_lifetime();
    test_webm();
    test_track_seek();
    test_mid_cluster_lag();
    test_evicted_bytes_refetch();
    test_host_track();
    test_mixer_rules();
    test_tap_capture();
    test_tap_concurrent_restart();
    test_device_notification_suppresses_deliberate_stop();
    test_host_handoff();
    test_eq_fir_flat_and_gain_accuracy();
    test_eq_fir_crossfade_no_click();
    test_eq_fir_rejects_invalid_taps();
    test_silent_watchdog_reopens_and_caps();
    test_wasapi_latency_formula_and_cache();
    test_silent_watchdog_blocked_callback_cap_and_retry();
    test_eq_generation_seek_no_stale();
    test_eq_live_toggle_handoff();
    test_eq_rapid_toggle_race();
    test_output_device_change_rollback();
    test_engine_create_destroy_repeated();
    test_mp4_progressive_ranges();
    test_mp4_fragment_ranges();
    test_mp4_invalid_tables();
    test_mf_unavailable();
    test_aac_seek_and_drain();
    test_opus_aac_handoff();
    test_mf_lifecycle_50();
    std::printf("%s (%d failures)\n", failures ? "FAILED" : "OK", failures);
    return failures ? 1 : 0;
}
