// M9 shared WebM lacing tests (RFC 9559):
//   flags bits 1..2: 0 = none, 1 = Xiph, 2 = fixed-size, 3 = EBML-sized.
// Covers fixed-size divisibility, Xiph sizes, signed EBML deltas, invalid totals, truncated headers and
// malformed block rejection through the shared parse_cluster() used by playback and the cached probe.
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

#include "../src/webm.h"

namespace weblacing {

inline void append(std::vector<uint8_t>& dst, const std::vector<uint8_t>& src) {
    dst.insert(dst.end(), src.begin(), src.end());
}

inline void put_size8(std::vector<uint8_t>& v, uint64_t n) {
    v.push_back(0x01);
    for (int i = 6; i >= 0; --i) v.push_back(static_cast<uint8_t>((n >> (8 * i)) & 0xFF));
}

inline std::vector<uint8_t> ebml_el(uint32_t id, const std::vector<uint8_t>& body) {
    std::vector<uint8_t> v;
    if (id > 0xFFFFFFu) v.push_back(static_cast<uint8_t>(id >> 24));
    if (id > 0xFFFFu) v.push_back(static_cast<uint8_t>((id >> 16) & 0xFF));
    if (id > 0xFFu) v.push_back(static_cast<uint8_t>((id >> 8) & 0xFF));
    v.push_back(static_cast<uint8_t>(id & 0xFF));
    put_size8(v, body.size());
    append(v, body);
    return v;
}

inline xc::WebmHeader base_header() {
    xc::WebmHeader h;
    h.track_number = 1;
    h.timecode_scale = 1000000;
    h.pre_skip = 312;
    h.channels = 2;
    return h;
}

inline std::vector<uint8_t> timecode0() {
    return ebml_el(xc::ebml::kTimecode, std::vector<uint8_t>{0});
}

inline std::vector<uint8_t> cluster_with(const std::vector<uint8_t>& children) {
    std::vector<uint8_t> body = timecode0();
    append(body, children);
    return ebml_el(xc::ebml::kCluster, body);
}

inline std::vector<uint8_t> block_element(uint32_t id, uint8_t lacing,
                                          const std::vector<uint8_t>& after_flags) {
    std::vector<uint8_t> b = {0x81, 0, 0, static_cast<uint8_t>(0x80 | ((lacing & 3) << 1))};
    append(b, after_flags);
    return ebml_el(id, b);
}

inline std::vector<uint8_t> laced_block(uint8_t lacing, const std::vector<uint8_t>& after_flags) {
    return block_element(xc::ebml::kSimpleBlock, lacing, after_flags);
}

inline bool parse_cluster_bytes(const std::vector<uint8_t>& bytes, xc::Cluster* c) {
    xc::WebmHeader h = base_header();
    *c = xc::Cluster{};
    c->offset = 1000;
    return xc::parse_cluster(bytes.data(), bytes.size(), h, c);
}

inline bool parse_block_cluster(const std::vector<uint8_t>& block, xc::Cluster* c) {
    return parse_cluster_bytes(cluster_with(block), c);
}

inline std::vector<uint8_t> make_payload(const std::vector<size_t>& sizes, uint8_t seed = 0x20) {
    std::vector<uint8_t> out;
    for (size_t s : sizes) {
        for (size_t i = 0; i < s; ++i) {
            out.push_back(static_cast<uint8_t>(seed + ((i * 7u + out.size() * 29u) & 0x7Fu)));
        }
    }
    return out;
}

inline std::vector<uint8_t> xiph_size(size_t s) {
    std::vector<uint8_t> out;
    while (s >= 255) {
        out.push_back(255);
        s -= 255;
    }
    out.push_back(static_cast<uint8_t>(s));  // includes the required 0 terminator for multiples of 255
    return out;
}

inline std::vector<uint8_t> vint_bytes(uint64_t raw, int l) {
    std::vector<uint8_t> out(static_cast<size_t>(l), 0);
    uint64_t v = raw;
    for (int i = l - 1; i >= 0; --i) {
        out[static_cast<size_t>(i)] = static_cast<uint8_t>(v & 0xFF);
        v >>= 8;
    }
    out[0] = static_cast<uint8_t>(out[0] | (0x80u >> (l - 1)));
    return out;
}

inline std::vector<uint8_t> uint_vint(uint64_t value) {
    for (int l = 1; l <= 8; ++l) {
        const uint64_t max_raw = (uint64_t(1) << (7 * l)) - 2;  // all-ones is reserved as unknown size
        if (value <= max_raw) return vint_bytes(value, l);
    }
    return {};
}

inline std::vector<uint8_t> signed_vint(int64_t delta) {
    for (int l = 1; l <= 8; ++l) {
        const int64_t bias = (int64_t(1) << (7 * l - 1)) - 1;
        const uint64_t max_raw = (uint64_t(1) << (7 * l)) - 2;
        const int64_t max_delta = static_cast<int64_t>(max_raw - static_cast<uint64_t>(bias));
        if (delta < -bias || delta > max_delta) continue;
        return vint_bytes(static_cast<uint64_t>(delta + bias), l);
    }
    return {};
}

inline std::vector<uint8_t> fixed_body(size_t count, size_t each, uint8_t seed = 0x20) {
    std::vector<uint8_t> body;
    body.push_back(static_cast<uint8_t>(count - 1));
    append(body, make_payload(std::vector<size_t>(count, each), seed));
    return body;
}

inline std::vector<uint8_t> xiph_body(const std::vector<size_t>& sizes, uint8_t seed = 0x20) {
    std::vector<uint8_t> body;
    body.push_back(static_cast<uint8_t>(sizes.size() - 1));
    for (size_t i = 0; i + 1 < sizes.size(); ++i) append(body, xiph_size(sizes[i]));
    append(body, make_payload(sizes, seed));
    return body;
}

inline std::vector<uint8_t> ebml_body(const std::vector<size_t>& sizes, uint8_t seed = 0x20) {
    std::vector<uint8_t> body;
    body.push_back(static_cast<uint8_t>(sizes.size() - 1));
    if (sizes.size() > 1) {
        append(body, uint_vint(sizes[0]));
        for (size_t i = 1; i + 1 < sizes.size(); ++i) {
            append(body, signed_vint(static_cast<int64_t>(sizes[i]) - static_cast<int64_t>(sizes[i - 1])));
        }
    }
    append(body, make_payload(sizes, seed));
    return body;
}

inline void expect_frames(uint8_t lacing, const std::vector<uint8_t>& body,
                          const std::vector<size_t>& expected) {
    xc::Cluster c;
    const bool ok = parse_block_cluster(laced_block(lacing, body), &c);
    CHECK(ok);
    CHECK(c.packets.size() == expected.size());
    if (!ok || c.packets.size() != expected.size()) return;
    for (size_t i = 0; i < expected.size(); ++i) {
        CHECK(c.packets[i].size == expected[i]);
        CHECK(c.packets[i].offset > c.offset);
        if (i > 0) {
            CHECK(c.packets[i].offset ==
                  c.packets[i - 1].offset + static_cast<int64_t>(c.packets[i - 1].size));
        }
    }
    CHECK(c.packets.back().offset + static_cast<int64_t>(c.packets.back().size) == c.end);
}

inline void expect_reject(uint8_t lacing, const std::vector<uint8_t>& body) {
    xc::Cluster c;
    const bool ok = parse_block_cluster(laced_block(lacing, body), &c);
    CHECK(!ok);
    CHECK(c.packets.empty());
}

inline void run() {
    using namespace xc::ebml;

    // Non-laced behavior is preserved; an empty non-laced payload is malformed.
    {
        expect_frames(0, make_payload({7}), {7});
        expect_reject(0, {});
    }

    // Fixed-size lacing (flag 2): count byte (frames - 1) then equal-sized frames, exact divisibility.
    {
        expect_frames(2, fixed_body(1, 5), {5});
        expect_frames(2, fixed_body(2, 3), {3, 3});
        expect_frames(2, fixed_body(5, 4), {4, 4, 4, 4, 4});
        // Leading zero payload bytes would make the old inverted flag-2-as-EBML parser fail immediately.
        std::vector<uint8_t> zeros{1};
        zeros.insert(zeros.end(), 6, 0);
        expect_frames(2, zeros, {3, 3});
        // Divisibility failure and invalid totals.
        std::vector<uint8_t> indivisible{1};
        append(indivisible, make_payload({2, 3}));
        expect_reject(2, indivisible);
        std::vector<uint8_t> too_short{2};
        append(too_short, make_payload({1, 1}));
        expect_reject(2, too_short);
        std::vector<uint8_t> zero_total{0};
        expect_reject(2, zero_total);
        expect_reject(2, {});
    }

    // Xiph lacing (flag 1): sum of first count-1 sizes with 255 continuations, last frame derived.
    {
        expect_frames(1, xiph_body({4}), {4});
        expect_frames(1, xiph_body({3, 4}), {3, 4});
        expect_frames(1, xiph_body({300, 5, 7}), {300, 5, 7});
        expect_frames(1, xiph_body({255, 2}), {255, 2});
        expect_reject(1, std::vector<uint8_t>{1, 255});
        expect_reject(1, std::vector<uint8_t>{0});
        std::vector<uint8_t> empty_last{1, 3};
        append(empty_last, make_payload({3}));
        expect_reject(1, empty_last);
        std::vector<uint8_t> zero_size{1, 0};
        append(zero_size, make_payload({4}));
        expect_reject(1, zero_size);
        std::vector<uint8_t> over{2, 3, 5};
        append(over, make_payload({7}));
        expect_reject(1, over);
        expect_reject(1, std::vector<uint8_t>{1, 255, 255});
    }

    // EBML lacing (flag 3): first size unsigned vint, subsequent sizes signed deltas around bias.
    {
        expect_frames(3, ebml_body({5}), {5});
        expect_frames(3, ebml_body({4, 6, 6, 9}), {4, 6, 6, 9});
        expect_frames(3, ebml_body({3, 4, 3, 3, 6}), {3, 4, 3, 3, 6});
        CHECK(uint_vint(800) == (std::vector<uint8_t>{0x43, 0x20}));
        CHECK(signed_vint(-300) == (std::vector<uint8_t>{0x5E, 0xD3}));
        expect_frames(3, ebml_body({800, 500, 1000}), {800, 500, 1000});

        std::vector<uint8_t> underflow{2};
        append(underflow, uint_vint(4));
        append(underflow, signed_vint(-10));
        append(underflow, make_payload({10}));
        expect_reject(3, underflow);

        std::vector<uint8_t> zero_first{1};
        append(zero_first, uint_vint(0));
        append(zero_first, make_payload({4}));
        expect_reject(3, zero_first);

        // Delta steps that reach zero or push a size beyond the remaining payload.
        std::vector<uint8_t> zero_after_delta{2};
        append(zero_after_delta, uint_vint(4));
        append(zero_after_delta, signed_vint(-4));
        append(zero_after_delta, make_payload({10}));
        expect_reject(3, zero_after_delta);
        std::vector<uint8_t> over_payload{2};
        append(over_payload, uint_vint(4));
        append(over_payload, signed_vint(5));
        append(over_payload, make_payload({10}));
        expect_reject(3, over_payload);

        std::vector<uint8_t> huge{2};
        append(huge, uint_vint(4));
        append(huge, signed_vint(2000000));
        append(huge, make_payload({10}));
        expect_reject(3, huge);

        const int64_t max8_delta = (int64_t(1) << 55) - 1;
        std::vector<uint8_t> big_neg{2};
        append(big_neg, uint_vint(4));
        append(big_neg, signed_vint(-max8_delta));
        append(big_neg, make_payload({10}));
        expect_reject(3, big_neg);
        std::vector<uint8_t> big_pos{2};
        append(big_pos, uint_vint(4));
        append(big_pos, signed_vint(max8_delta));
        append(big_pos, make_payload({10}));
        expect_reject(3, big_pos);

        std::vector<uint8_t> ones_first{1, 0xFF};
        append(ones_first, make_payload({4}));
        expect_reject(3, ones_first);
        std::vector<uint8_t> ones_delta{2};
        append(ones_delta, uint_vint(4));
        ones_delta.push_back(0xFF);
        append(ones_delta, make_payload({10}));
        expect_reject(3, ones_delta);

        expect_reject(3, std::vector<uint8_t>{1});
        expect_reject(3, std::vector<uint8_t>{1, 0x40});
        expect_reject(3, std::vector<uint8_t>{1, 0x00});
        expect_reject(3, std::vector<uint8_t>{1, 0x84});
        std::vector<uint8_t> short_payload{1};
        append(short_payload, uint_vint(4));
        append(short_payload, make_payload({3}));
        expect_reject(3, short_payload);
        std::vector<uint8_t> empty_last{2};
        append(empty_last, uint_vint(4));
        append(empty_last, signed_vint(2));
        append(empty_last, make_payload({10}));
        expect_reject(3, empty_last);
    }

    // Truncated cluster/block structures and BlockGroup handling through the shared parser.
    {
        auto good_cluster = cluster_with(laced_block(2, fixed_body(2, 3)));
        xc::Cluster c;
        std::vector<uint8_t> truncated(good_cluster.begin(), good_cluster.end() - 1);
        CHECK(!parse_cluster_bytes(truncated, &c));
        CHECK(c.packets.empty());

        std::vector<uint8_t> short_block_data{0x81, 0, 0};
        CHECK(!parse_block_cluster(ebml_el(kSimpleBlock, short_block_data), &c));

        std::vector<uint8_t> bad_body = timecode0();
        bad_body.push_back(0xE7);
        bad_body.push_back(0x81);  // claims a 1-byte payload with no bytes following
        CHECK(!parse_cluster_bytes(ebml_el(kCluster, bad_body), &c));

        auto bg_block = block_element(kBlock, 1, xiph_body({3, 4}));
        auto bg = ebml_el(kBlockGroup, bg_block);
        xc::Cluster cb;
        CHECK(parse_block_cluster(bg, &cb));
        CHECK(cb.packets.size() == 2);
        if (cb.packets.size() == 2) {
            CHECK(cb.packets[0].size == 3 && cb.packets[1].size == 4);
        }
        std::vector<uint8_t> bad_lace{1, 2, 3, 4, 5, 6};
        auto bad_bg = ebml_el(kBlockGroup, block_element(kBlock, 2, bad_lace));
        CHECK(!parse_block_cluster(bad_bg, &c));
        CHECK(c.packets.empty());
        auto empty_bg = ebml_el(kBlockGroup, std::vector<uint8_t>{});
        CHECK(!parse_block_cluster(empty_bg, &c));

        // Blocks for other tracks are still ignored while the audio track is parsed.
        std::vector<uint8_t> other{0x82, 0, 0, 0x80, 0xAA};
        std::vector<uint8_t> children;
        append(children, ebml_el(kSimpleBlock, other));
        append(children, laced_block(2, fixed_body(2, 3)));
        xc::Cluster mixed;
        CHECK(parse_cluster_bytes(cluster_with(children), &mixed));
        CHECK(mixed.packets.size() == 2);
    }
}

}  // namespace weblacing

static void test_webm_lacing() {
    weblacing::run();
}
