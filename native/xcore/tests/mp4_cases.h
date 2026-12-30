// Test-only MP4 (ISO-BMFF) fixture builder: progressive (moov-first / mdat-first tail moov, co64, elst,
// iTunSMPB, extended sizes) and fragmented (mvex/trex, sidx v0/v1, tfdt v0/v1, two truns per moof).
#pragma once

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <functional>
#include <string>
#include <vector>

#include "aac_fixtures.h"

namespace testmedia {

struct Mp4Options {
    bool fragmented = false;
    bool with_sidx = false;
    bool sidx_v1 = false;
    bool sidx_leading_free = false;
    bool sidx_skip_empty_fragments = false;
    bool sidx_grouped = false;
    bool sidx_partial = false;
    bool sidx_understated = false;
    uint32_t media_timescale = 0;  // 0 = media rate; e.g. 88200 with 44100 gives fractional trim origins
    bool tail_moov = false;
    bool co64 = false;
    bool use_elst = true;
    bool elst_v1 = false;
    bool elst_v1_max = false;
    bool leading_empty_edit = false;
    int empty_edit_ms = 250;
    bool use_itun = false;
    bool stsc_grouped = true;
    bool constant_stsz = false;
    bool extended_mdat = false;
    bool size_zero_mdat = false;
    bool split_truns = false;
    bool explicit_base_offset = false;
    bool older_tfdt_v0 = false;
    bool sparse_fragments = false;
    bool trun_durations_on_odd = true;
    int fragment_count = 6;
    bool bad_descriptor = false;
    bool encrypted = false;
    bool video_track = false;
    bool unsupported_edit_rate = false;
    bool nonzero_ctts = false;
    bool missing_dref = false;
    bool external_dref = false;
    bool protection_metadata = false;
    bool trex_desc2 = false;
    bool extra_traf = false;
    bool overlapping_split_truns = false;
    bool trailing_stsc_run = false;
    bool malformed_edts = false;
    bool truncate_trun = false;
    bool explicit_base_negative = false;
    bool omit_tfdt_after_first = false;
    bool trun_spike = false;
    bool zero_mvhd_duration = false;
    bool understated_mvhd_duration = false;
    bool bad_itun_padding = false;
    bool itun_understated = false;
    int64_t tfdt_bias = 0;
    uint32_t trex_default_size = 0;
    bool trex_desc_zero = false;
    bool trun_extra_bytes = false;
    bool tfhd_extra_bytes = false;
    bool tfhd_version_nonzero = false;
    bool stts_extra_bytes = false;
    bool one_trun_per_sample = false;
    bool implicit_default_samples = false;
    bool implicit_default_explicit_offset = false;  // H4: implicit default sizes with explicit trun data_offset
    bool leading_empty_fragment = false;
    int leading_free_boxes = 0;
    int64_t leading_fragment_padding = 0;  // top-level free box before the first fragment (H2/H11 placement)
    int leading_free_between_moof_mdat = 0;  // implicit first-mdat search: tiny free boxes after moof (H4)
    std::vector<int> frag_counts;
    uint32_t stts_fixed_delta = 0;
    uint32_t sample_duration_override = 0;
    int64_t between_fragment_padding = 0;  // one free box inserted after fragment 0
    // H2 multi-mdat fixtures: two explicit-offset runs in successive mdats (optionally with a free box
    // between them) and an unreferenced trailing mdat that must not affect deterministic fragment extent.
    bool multi_mdat = false;
    int64_t multi_mdat_gap = 0;
    bool multi_mdat_gap_skip = false;   // H2: gap box is `skip` instead of `free`
    bool unreferenced_trailing_mdat = false;
    int extra_trex_ids = 0;  // H4: extra distinct trex track IDs (bounded to 65535 total)
    int64_t moov_extra_bytes = 0;       // H3: free box inside moov (large tail moov)
    int64_t sidx_pad_bytes = 0;         // H3: zero padding after sidx refs (large sidx box)
    int leading_mdat_boxes = 0;         // H4: empty mdat boxes between moof and referenced mdat
    int64_t sidx_first_offset_override = -1;  // H1: patch sidx first_offset (e.g., forged inside free)
    bool mehd = false;                  // optional mvex/mehd duration (movie timescale)
    bool mehd_v1 = false;
    uint64_t mehd_duration = 0;
    // L1 FullBox version/flags mutations for table boxes (supported defaults are 0).
    int stts_version = 0; uint32_t stts_flags = 0;
    int stsc_version = 0; uint32_t stsc_flags = 0;
    int stsz_version = 0; uint32_t stsz_flags = 0;
    int stco_version = 0; uint32_t stco_flags = 0;
    int ctts_version = 0; uint32_t ctts_flags = 0;
    int elst_version = -1; uint32_t elst_flags = 0;
    int trex_version = 0; uint32_t trex_flags = 0;
    int tfhd_version = -1;
    int trun_version = 0;
    uint32_t sidx_flags = 0;
};

namespace mp4b {

inline void u8(std::vector<uint8_t>& v, uint8_t x) { v.push_back(x); }
inline void u16(std::vector<uint8_t>& v, uint16_t x) {
    v.push_back(static_cast<uint8_t>(x >> 8));
    v.push_back(static_cast<uint8_t>(x));
}
inline void u32(std::vector<uint8_t>& v, uint32_t x) {
    v.push_back(static_cast<uint8_t>(x >> 24));
    v.push_back(static_cast<uint8_t>(x >> 16));
    v.push_back(static_cast<uint8_t>(x >> 8));
    v.push_back(static_cast<uint8_t>(x));
}
inline void u64(std::vector<uint8_t>& v, uint64_t x) {
    u32(v, static_cast<uint32_t>(x >> 32));
    u32(v, static_cast<uint32_t>(x));
}
inline void raw(std::vector<uint8_t>& v, const std::string& s) {
    v.insert(v.end(), s.begin(), s.end());
}
inline std::vector<uint8_t> box(const char type[5], const std::vector<uint8_t>& payload) {
    std::vector<uint8_t> out;
    out.reserve(8 + payload.size());
    u32(out, static_cast<uint32_t>(8 + payload.size()));
    raw(out, std::string(type, 4));
    out.insert(out.end(), payload.begin(), payload.end());
    return out;
}
inline std::vector<uint8_t> fullbox(const char type[5], uint8_t version, uint32_t flags,
                                    const std::vector<uint8_t>& payload) {
    std::vector<uint8_t> p;
    u8(p, version);
    u8(p, static_cast<uint8_t>(flags >> 16));
    u8(p, static_cast<uint8_t>(flags >> 8));
    u8(p, static_cast<uint8_t>(flags));
    p.insert(p.end(), payload.begin(), payload.end());
    return box(type, p);
}
inline void append(std::vector<uint8_t>& dst, const std::vector<uint8_t>& x) {
    dst.insert(dst.end(), x.begin(), x.end());
}
inline void desc_len(std::vector<uint8_t>& v, uint32_t len, bool longform) {
    if (longform) {
        // 4-byte variable-length descriptor length.
        u8(v, 0x80 | ((len >> 21) & 0x7F));
        u8(v, 0x80 | ((len >> 14) & 0x7F));
        u8(v, 0x80 | ((len >> 7) & 0x7F));
        u8(v, static_cast<uint8_t>(len & 0x7F));
    } else {
        u8(v, static_cast<uint8_t>(len & 0x7F));
    }
}
inline std::vector<uint8_t> desc(uint8_t tag, const std::vector<uint8_t>& payload, bool longform) {
    std::vector<uint8_t> out;
    u8(out, tag);
    desc_len(out, static_cast<uint32_t>(payload.size()), longform);
    out.insert(out.end(), payload.begin(), payload.end());
    return out;
}

}  // namespace mp4b

inline std::vector<uint8_t> build_esds(const AacFixture& f, const Mp4Options& opt) {
    using namespace mp4b;
    std::vector<uint8_t> dsi = desc(0x05, f.asc, opt.bad_descriptor ? false : true);
    if (opt.bad_descriptor) {
        // Wrong nested tag in place of DecoderSpecificInfo.
        dsi = desc(0x06, f.asc, false);
    }
    std::vector<uint8_t> dc;
    u8(dc, 0x40);   // MPEG-4 Audio
    u8(dc, 0x15);   // audio stream
    u8(dc, 0); u8(dc, 0); u8(dc, 0);  // bufferSizeDB
    u32(dc, 128000);                  // maxBitrate
    u32(dc, 128000);                  // avgBitrate
    append(dc, dsi);
    std::vector<uint8_t> es;
    u16(es, 1);  // ES_ID
    u8(es, 0);   // flags
    append(es, desc(0x04, dc, true));
    append(es, desc(0x06, std::vector<uint8_t>{0x02}, false));
    return fullbox("esds", 0, 0, desc(0x03, es, true));
}

inline std::vector<uint8_t> build_mp4(const AacFixture& f, const Mp4Options& opt,
                                      std::vector<std::pair<int64_t, int64_t>>* au_ranges = nullptr) {
    using namespace mp4b;
    const int n = static_cast<int>(f.aus.size());
    const int rate = f.rate;
    const uint32_t movie_ts = static_cast<uint32_t>(rate);
    const uint32_t md_ts = opt.media_timescale ? opt.media_timescale : static_cast<uint32_t>(rate);
    auto md_ticks = [&](int64_t frames) -> int64_t {
        if (md_ts == static_cast<uint32_t>(rate)) return frames;
        const int64_t q = frames / rate;
        const int64_t r = frames % rate;
        // Nearest-rounded cumulative media ticks (works for coarse timescales such as 1000).
        return q * static_cast<int64_t>(md_ts) +
               (r * static_cast<int64_t>(md_ts) + static_cast<int64_t>(rate) / 2) / rate;
    };
    const int64_t total_decode = static_cast<int64_t>(n) * 1024;
    const int64_t total_decode_md = md_ticks(total_decode);
    const int64_t pres_frames = f.presentation_frames;
    const int64_t trim_delay = f.trim_delay_ticks;
    std::vector<int64_t> au_sizes;
    for (const auto& a : f.aus) au_sizes.push_back(static_cast<int64_t>(a.size()));
    std::vector<int64_t> au_pos(n, 0);
    int64_t payload_total = 0;
    for (int i = 0; i < n; ++i) {
        au_pos[i] = payload_total;
        payload_total += au_sizes[i];
    }

    auto build_ftyp = [&]() {
        std::vector<uint8_t> p;
        raw(p, "M4A ");
        u32(p, 0);
        raw(p, "isom");
        raw(p, "iso2");
        raw(p, "mp42");
        raw(p, "M4A ");
        return box("ftyp", p);
    };

    auto build_sample_entry = [&]() {
        std::vector<uint8_t> p;
        for (int i = 0; i < 6; ++i) u8(p, 0);
        u16(p, 1);  // data_reference_index
        u16(p, 0); u16(p, 0);  // version, revision
        u32(p, 0);  // vendor
        u16(p, static_cast<uint16_t>(f.channels));
        u16(p, 16);  // sample size
        u16(p, 0); u16(p, 0);
        u32(p, static_cast<uint32_t>(rate) << 16);
        if (opt.protection_metadata) append(p, box("sinf", {}));
        append(p, build_esds(f, opt));
        return box(opt.encrypted ? "enca" : "mp4a", p);
    };

    auto build_dinf = [&]() {
        std::vector<uint8_t> urlp;
        u8(urlp, 0); u8(urlp, 0); u8(urlp, 0); u8(urlp, opt.external_dref ? 0 : 1);  // self-contained flag
        std::vector<uint8_t> drefp;
        u32(drefp, 1);
        append(drefp, box("url ", urlp));
        std::vector<uint8_t> p;
        append(p, fullbox("dref", 0, 0, drefp));
        return box("dinf", p);
    };

    // Build one audio trak given chunk offsets (empty for fragmented files).
    auto build_trak = [&](const std::vector<int64_t>& chunk_offsets, const std::vector<int>& chunk_counts,
                          const char* handler, uint32_t track_id, bool audio) {
        std::vector<uint8_t> p;
        // tkhd v0
        {
            std::vector<uint8_t> t;
            u32(t, 0); u32(t, 0);          // creation, modification
            u32(t, track_id);              // track id
            u32(t, 0);                     // reserved
            u32(t, static_cast<uint32_t>(audio ? total_decode : 0));  // duration
            u32(t, 0); u32(t, 0);          // reserved
            u16(t, 0); u16(t, 0);          // layer, alternate group
            u16(t, 0x0100); u16(t, 0);     // volume, reserved
            // unity matrix
            u32(t, 0x00010000); u32(t, 0); u32(t, 0);
            u32(t, 0); u32(t, 0x00010000); u32(t, 0);
            u32(t, 0); u32(t, 0); u32(t, 0x40000000);
            u32(t, 0); u32(t, 0);          // width, height
            append(p, fullbox("tkhd", 0, 0x000003, t));
        }
        // edts/elst (audio only)
        if (audio && opt.use_elst) {
            std::vector<uint8_t> el;
            u32(el, 0);  // placeholder count later
            std::vector<std::pair<int64_t, int64_t>> entries;  // duration(movie), media_time(media)
            if (opt.leading_empty_edit) {
                const int64_t ed = static_cast<int64_t>(opt.empty_edit_ms) * movie_ts / 1000;
                entries.push_back({ed, -1});
            }
            entries.push_back({pres_frames * static_cast<int64_t>(movie_ts) / rate, trim_delay});
            el.clear();
            u32(el, static_cast<uint32_t>(entries.size()));
            for (auto& e : entries) {
                if (opt.elst_v1 && opt.elst_v1_max) {
                    u64(el, 0x7FFFFFFFFFFFFFFFull);
                    u64(el, 0x7FFFFFFFFFFFFFFFull);
                } else if (opt.elst_v1) {
                    u64(el, static_cast<uint64_t>(e.first));
                    u64(el, static_cast<uint64_t>(e.second));
                } else {
                    u32(el, static_cast<uint32_t>(e.first));
                    u32(el, static_cast<uint32_t>(static_cast<int32_t>(e.second)));
                }
                u32(el, opt.unsupported_edit_rate ? 0x00020000u : 0x00010000u);
            }
            std::vector<uint8_t> ep;
            const int elst_ver = opt.elst_version >= 0 ? opt.elst_version : (opt.elst_v1 ? 1 : 0);
            append(ep, fullbox("elst", static_cast<uint8_t>(elst_ver), opt.elst_flags, el));
            if (opt.malformed_edts) append(ep, box("free", {}));  // unexpected edts child
            append(p, box("edts", ep));
        }
        // mdia
        {
            std::vector<uint8_t> md;
            {
                std::vector<uint8_t> m;
                u32(m, 0); u32(m, 0);
                u32(m, md_ts);
                u32(m, static_cast<uint32_t>(total_decode_md));
                u16(m, 0x55C4);  // und
                u16(m, 0);
                append(md, fullbox("mdhd", 0, 0, m));
            }
            {
                std::vector<uint8_t> h;
                u32(h, 0);
                raw(h, std::string(handler, 4));
                u32(h, 0); u32(h, 0); u32(h, 0);
                raw(h, audio ? "SoundHandler" : "VideoHandler");
                u8(h, 0);
                append(md, fullbox("hdlr", 0, 0, h));
            }
            if (audio) {
                std::vector<uint8_t> minf;
                {
                    std::vector<uint8_t> sm;
                    u16(sm, 0); u16(sm, 0);  // balance, reserved
                    append(minf, fullbox("smhd", 0, 0, sm));
                }
                if (!opt.missing_dref) append(minf, build_dinf());
                // stbl
                std::vector<uint8_t> stbl;
                {
                    std::vector<uint8_t> stsd;
                    u32(stsd, 1);
                    append(stsd, build_sample_entry());
                    append(stbl, fullbox("stsd", 0, 0, stsd));
                }
                if (!opt.fragmented) {
                    // stts (two runs to exercise runs)
                    {
                        std::vector<uint8_t> st;
                        // Variable per-AU ticks for coarse non-divisible timescales; grouped into runs.
                        std::vector<std::pair<uint32_t, uint32_t>> stts_runs;
                        if (opt.stts_fixed_delta != 0) {
                            stts_runs.push_back({static_cast<uint32_t>(n), opt.stts_fixed_delta});
                        } else {
                            for (int i = 0; i < n; ++i) {
                                const int64_t t0 = md_ticks(static_cast<int64_t>(i) * 1024);
                                const int64_t t1 = md_ticks(static_cast<int64_t>(i + 1) * 1024);
                                const uint32_t delta = static_cast<uint32_t>(t1 - t0);
                                if (!stts_runs.empty() && stts_runs.back().second == delta) {
                                    ++stts_runs.back().first;
                                } else {
                                    stts_runs.push_back({1u, delta});
                                }
                            }
                        }
                        u32(st, static_cast<uint32_t>(stts_runs.size()));
                        for (const auto& rr : stts_runs) {
                            u32(st, rr.first);
                            u32(st, rr.second);
                        }
                        if (opt.stts_extra_bytes) u32(st, 0);
                        append(stbl, fullbox("stts", static_cast<uint8_t>(opt.stts_version), opt.stts_flags, st));
                    }
                    // stsc
                    {
                        std::vector<uint8_t> sc;
                        u32(sc, static_cast<uint32_t>(opt.stsc_grouped ? 1 : 0));
                        if (opt.stsc_grouped) {
                            // first chunk may have a different count if last chunk differs; build runs.
                            // chunk_counts generated consistently below.
                            size_t entries_pos = sc.size() - 4;
                            std::vector<std::pair<uint32_t, uint32_t>> runs;
                            for (size_t i = 0; i < chunk_counts.size(); ++i) {
                                uint32_t spc = static_cast<uint32_t>(chunk_counts[i]);
                                if (runs.empty() || runs.back().second != spc) {
                                    runs.push_back({static_cast<uint32_t>(i + 1), spc});
                                }
                            }
                            sc.clear();
                            u32(sc, static_cast<uint32_t>(runs.size()));
                            for (auto& r : runs) {
                                u32(sc, r.first);
                                u32(sc, r.second);
                                u32(sc, 1);
                            }
                            (void)entries_pos;
                        } else {
                            // one sample per chunk
                            sc.clear();
                            u32(sc, 1);
                            u32(sc, 1); u32(sc, 1); u32(sc, 1);
                        }
                        if (opt.trailing_stsc_run) {
                            std::vector<uint8_t> extra;
                            u32(extra, static_cast<uint32_t>(chunk_counts.size()) + 10);
                            u32(extra, 1);
                            u32(extra, 1);
                            const uint32_t old_count = (static_cast<uint32_t>(sc[0]) << 24) |
                                                       (static_cast<uint32_t>(sc[1]) << 16) |
                                                       (static_cast<uint32_t>(sc[2]) << 8) | sc[3];
                            sc[0] = static_cast<uint8_t>((old_count + 1) >> 24);
                            sc[1] = static_cast<uint8_t>((old_count + 1) >> 16);
                            sc[2] = static_cast<uint8_t>((old_count + 1) >> 8);
                            sc[3] = static_cast<uint8_t>(old_count + 1);
                            append(sc, extra);
                        }
                        append(stbl, fullbox("stsc", static_cast<uint8_t>(opt.stsc_version), opt.stsc_flags, sc));
                    }
                    // stsz
                    {
                        std::vector<uint8_t> sz;
                        bool all_same = true;
                        for (int i = 1; i < n; ++i) {
                            if (au_sizes[i] != au_sizes[0]) { all_same = false; break; }
                        }
                        if (opt.constant_stsz && all_same && n > 0) {
                            u32(sz, static_cast<uint32_t>(au_sizes[0]));
                            u32(sz, static_cast<uint32_t>(n));
                        } else {
                            u32(sz, 0);
                            u32(sz, static_cast<uint32_t>(n));
                            for (int i = 0; i < n; ++i) u32(sz, static_cast<uint32_t>(au_sizes[i]));
                        }
                        append(stbl, fullbox("stsz", static_cast<uint8_t>(opt.stsz_version), opt.stsz_flags, sz));
                    }
                    // stco/co64
                    {
                        std::vector<uint8_t> co;
                        u32(co, static_cast<uint32_t>(chunk_offsets.size()));
                        for (int64_t o : chunk_offsets) {
                            if (opt.co64) u64(co, static_cast<uint64_t>(o));
                            else u32(co, static_cast<uint32_t>(o));
                        }
                        append(stbl, fullbox(opt.co64 ? "co64" : "stco", static_cast<uint8_t>(opt.stco_version),
                                             opt.stco_flags, co));
                    }
                    if (opt.nonzero_ctts) {
                        std::vector<uint8_t> ct;
                        u32(ct, 1);
                        u32(ct, static_cast<uint32_t>(n)); u32(ct, 100);
                        append(stbl, fullbox("ctts", static_cast<uint8_t>(opt.ctts_version), opt.ctts_flags, ct));
                    }
                } else {
                    // Empty fragmented sample tables.
                    append(stbl, fullbox("stts", 0, 0, std::vector<uint8_t>{0, 0, 0, 0}));
                    append(stbl, fullbox("stsc", 0, 0, std::vector<uint8_t>{0, 0, 0, 0}));
                    std::vector<uint8_t> sz;
                    u32(sz, 0); u32(sz, 0);
                    append(stbl, fullbox("stsz", 0, 0, sz));
                    append(stbl, fullbox("stco", 0, 0, std::vector<uint8_t>{0, 0, 0, 0}));
                }
                append(minf, box("stbl", stbl));
                append(md, box("minf", minf));
            } else {
                // Minimal empty minf for the rejected video track.
                append(md, box("minf", {}));
            }
            append(p, box("mdia", md));
        }
        return box("trak", p);
    };

    auto build_mvhd = [&]() {
        std::vector<uint8_t> m;
        u32(m, 0); u32(m, 0);
        u32(m, movie_ts);
        u32(m, opt.zero_mvhd_duration ? 0u : (opt.understated_mvhd_duration ? 1u : static_cast<uint32_t>(total_decode)));
        u32(m, 0x00010000);
        u16(m, 0x0100);
        u16(m, 0);
        u32(m, 0); u32(m, 0);
        // unity matrix
        u32(m, 0x00010000); u32(m, 0); u32(m, 0);
        u32(m, 0); u32(m, 0x00010000); u32(m, 0);
        u32(m, 0); u32(m, 0); u32(m, 0x40000000);
        for (int i = 0; i < 6; ++i) u32(m, 0);
        u32(m, 2);  // next_track_id
        return fullbox("mvhd", 0, 0, m);
    };

    auto build_mvex = [&]() {
        std::vector<uint8_t> mvex;
        std::vector<uint8_t> t;
        u32(t, 1);  // track id
        u32(t, opt.trex_desc_zero ? 0 : (opt.trex_desc2 ? 2 : 1));  // default sample description index
        u32(t, static_cast<uint32_t>(md_ticks(1024)));  // default sample duration
        u32(t, opt.trex_default_size);  // default sample size (0 -> trun sizes)
        u32(t, 0);     // default sample flags
        append(mvex, fullbox("trex", static_cast<uint8_t>(opt.trex_version), opt.trex_flags, t));
        for (int i = 0; i < opt.extra_trex_ids && 2 + i <= 65535; ++i) {
            std::vector<uint8_t> e;
            u32(e, static_cast<uint32_t>(2 + i));  // distinct bounded track ID
            u32(e, 1);
            u32(e, static_cast<uint32_t>(md_ticks(1024)));
            u32(e, 0);
            u32(e, 0);
            append(mvex, fullbox("trex", static_cast<uint8_t>(opt.trex_version), opt.trex_flags, e));
        }
        if (opt.mehd) {
            std::vector<uint8_t> md;
            if (opt.mehd_v1) u64(md, opt.mehd_duration);
            else u32(md, static_cast<uint32_t>(opt.mehd_duration));
            append(mvex, fullbox("mehd", opt.mehd_v1 ? 1 : 0, 0, md));
        }
        return box("mvex", mvex);
    };

    auto build_itun_udta = [&]() {
        char buf[128];
        int64_t pad = std::max<int64_t>(0, total_decode - trim_delay - pres_frames);
        int64_t original = pres_frames;
        if (opt.bad_itun_padding) pad = total_decode;
        if (opt.itun_understated) {
            original = std::max<int64_t>(1, total_decode / 2);
            pad = 0;  // incompatible with the full (later valid fragment) media length
        }
        std::snprintf(buf, sizeof(buf), " 00000000 %08X %08X %016llX", static_cast<unsigned>(trim_delay),
                      static_cast<unsigned>(pad), static_cast<unsigned long long>(original));
        std::vector<uint8_t> mean;
        u32(mean, 0);
        raw(mean, "com.apple.iTunes");
        std::vector<uint8_t> name;
        u32(name, 0);
        raw(name, "iTunSMPB");
        std::vector<uint8_t> data;
        u32(data, 1);
        u32(data, 0);
        raw(data, std::string(buf));
        std::vector<uint8_t> item;
        append(item, box("mean", mean));
        append(item, box("name", name));
        append(item, box("data", data));
        std::vector<uint8_t> ilst = box("ilst", box("----", item));
        std::vector<uint8_t> meta;
        u32(meta, 0);  // fullbox version/flags
        append(meta, ilst);
        return box("udta", box("meta", meta));
    };

    std::vector<uint8_t> ftyp = build_ftyp();
    std::vector<uint8_t> moov;
    std::vector<uint8_t> out;
    if (!opt.fragmented) {
        const bool grouped = opt.stsc_grouped;
        std::vector<int> chunk_counts;
        std::vector<int> chunk_starts;
        if (grouped) {
            int idx = 0;
            while (idx < n) {
                int c = std::min(3, n - idx);
                chunk_starts.push_back(idx);
                chunk_counts.push_back(c);
                idx += c;
            }
        } else {
            for (int i = 0; i < n; ++i) {
                chunk_starts.push_back(i);
                chunk_counts.push_back(1);
            }
        }
        auto build_moov = [&](const std::vector<int64_t>& offs) {
            std::vector<uint8_t> mp;
            if (opt.moov_extra_bytes > 0) append(mp, box("free", std::vector<uint8_t>(static_cast<size_t>(opt.moov_extra_bytes), 0)));
            append(mp, build_mvhd());
            append(mp, build_trak(offs, chunk_counts, "soun", 1, true));
            if (opt.video_track) append(mp, build_trak({}, {}, "vide", 2, false));
            if (opt.use_itun) append(mp, build_itun_udta());
            return box("moov", mp);
        };
        std::vector<uint8_t> mdat_hdr;
        const bool ext = opt.extended_mdat;
        const bool zero = opt.size_zero_mdat && !opt.tail_moov;
        const int64_t mdat_hdr_len = zero ? 8 : (ext ? 16 : 8);
        std::vector<uint8_t> init_moov = build_moov(std::vector<int64_t>(chunk_starts.size(), 0));
        int64_t mdat_payload_start = 0;
        if (opt.tail_moov) {
            mdat_payload_start = static_cast<int64_t>(ftyp.size()) + mdat_hdr_len;
        } else {
            mdat_payload_start = static_cast<int64_t>(ftyp.size() + init_moov.size()) + mdat_hdr_len;
        }
        std::vector<int64_t> chunk_offsets;
        for (size_t c = 0; c < chunk_starts.size(); ++c) {
            chunk_offsets.push_back(mdat_payload_start + au_pos[chunk_starts[c]]);
        }
        moov = build_moov(chunk_offsets);
        // mdat header
        std::vector<uint8_t> mdat;
        const uint64_t mdat_size = static_cast<uint64_t>(mdat_hdr_len + payload_total);
        if (zero) {
            u32(mdat, 0);
            raw(mdat, "mdat");
        } else if (ext) {
            u32(mdat, 1);
            raw(mdat, "mdat");
            u64(mdat, mdat_size);
        } else {
            u32(mdat, static_cast<uint32_t>(mdat_size));
            raw(mdat, "mdat");
        }
        out.reserve(ftyp.size() + moov.size() + mdat.size() + payload_total);
        append(out, ftyp);
        if (opt.tail_moov) {
            append(out, mdat);
            append(out, moov);
        } else {
            append(out, moov);
            append(out, mdat);
        }
        const int64_t payload_start_final = static_cast<int64_t>(out.size());
        (void)payload_start_final;
        for (int i = 0; i < n; ++i) {
            if (au_ranges) au_ranges->push_back({mdat_payload_start + au_pos[i], mdat_payload_start + au_pos[i] + au_sizes[i]});
        }
        // Write AU payload at the computed mdat payload position (after header or tail moov layout).
        out.resize(static_cast<size_t>(mdat_payload_start));
        for (const auto& a : f.aus) append(out, a);
        if (opt.tail_moov) {
            size_t pos = static_cast<size_t>(mdat_payload_start) + static_cast<size_t>(payload_total);
            out.resize(pos);
            append(out, moov);
        }
        return out;
    }

    // ---- fragmented ----
    std::vector<int> frag_start, frag_count;
    if (!opt.frag_counts.empty()) {
        int idx = 0;
        for (int c : opt.frag_counts) {
            if (c < 0 || idx + c > n) break;
            frag_start.push_back(idx);
            frag_count.push_back(c);
            idx += c;
        }
    } else {
        int fcount = std::max(1, std::min(opt.fragment_count, n));
        int base = n / fcount;
        int rem = n % fcount;
        int idx = 0;
        for (int i = 0; i < fcount; ++i) {
            int c = base + (i < rem ? 1 : 0);
            if (c <= 0) continue;
            frag_start.push_back(idx);
            frag_count.push_back(c);
            idx += c;
        }
    }
    if (opt.leading_empty_fragment) {
        frag_start.insert(frag_start.begin(), 0);
        frag_count.insert(frag_count.begin(), 0);
    }
    auto build_moov_frag = [&]() {
        std::vector<uint8_t> mp;
        if (opt.moov_extra_bytes > 0) append(mp, box("free", std::vector<uint8_t>(static_cast<size_t>(opt.moov_extra_bytes), 0)));
        append(mp, build_mvhd());
        append(mp, build_trak({}, {}, "soun", 1, true));
        if (opt.video_track) append(mp, build_trak({}, {}, "vide", 2, false));
        append(mp, build_mvex());
        if (opt.use_itun) append(mp, build_itun_udta());
        return box("moov", mp);
    };
    moov = build_moov_frag();
    append(out, ftyp);
    append(out, moov);
    // Fragment descriptors. Map an optional nonzero tfdt_bias to its grid AU base so cumulative
    // fragment/sample timestamps stay on the absolute rounded LC grid even at coarse timescales.
    struct FragDesc {
        int first = 0;
        int count = 0;
        int64_t dts = 0;
        int64_t duration = 0;
        std::vector<uint8_t> moof;
        std::vector<uint8_t> mdat;
        int64_t moof_size = 0;
        int64_t total_size = 0;
    };
    std::vector<FragDesc> frags;
    auto ticks_for_au = [&](int64_t au_index) -> int64_t {
        return md_ticks(au_index * 1024);
    };
    int64_t grid_n0 = 0;
    if (opt.tfdt_bias != 0) {
        if (md_ts == static_cast<uint32_t>(rate)) {
            grid_n0 = opt.tfdt_bias / 1024;
        } else {
            const long double est = static_cast<long double>(opt.tfdt_bias) * rate /
                                    (1024.0L * static_cast<long double>(md_ts));
            int64_t center = static_cast<int64_t>(est);
            bool found = false;
            for (int64_t n = std::max<int64_t>(0, center - 3); n <= center + 3; ++n) {
                if (ticks_for_au(n) == opt.tfdt_bias) { grid_n0 = n; found = true; break; }
            }
            if (!found) grid_n0 = 0;
        }
    }
    auto truncate_box = [&](std::vector<uint8_t> r) -> std::vector<uint8_t> {
        if (opt.truncate_trun && r.size() > 3) {
            r.resize(r.size() - 3);
            const uint32_t ns = static_cast<uint32_t>(r.size());
            r[0] = static_cast<uint8_t>(ns >> 24);
            r[1] = static_cast<uint8_t>(ns >> 16);
            r[2] = static_cast<uint8_t>(ns >> 8);
            r[3] = static_cast<uint8_t>(ns);
        }
        return r;
    };
    auto build_moof_for = [&](size_t fi, const FragDesc& fd, int64_t moof_off, int64_t base_value,
                             int64_t data_offset) -> std::vector<uint8_t> {
        std::vector<uint8_t> tfp;
        u32(tfp, 1);  // track_ID
        if (opt.explicit_base_offset) u64(tfp, static_cast<uint64_t>(base_value));
        u32(tfp, 1);  // sample_description_index
        const uint32_t tf_flags = 0x000002u | (opt.explicit_base_offset ? 0x000001u : 0x020000u) |
                                  (fd.count == 0 ? 0x010000u : 0u);
        if (opt.tfhd_extra_bytes) {
            u32(tfp, 0);
        }
        std::vector<uint8_t> traf_payload;
        const uint8_t tfhd_ver = opt.tfhd_version >= 0
                                         ? static_cast<uint8_t>(opt.tfhd_version)
                                         : static_cast<uint8_t>(opt.tfhd_version_nonzero ? 1 : 0);
        append(traf_payload, fullbox("tfhd", tfhd_ver, tf_flags, tfp));
        if (fd.count > 0 && !(opt.omit_tfdt_after_first && fi > 0)) {
            if (opt.older_tfdt_v0) {
                std::vector<uint8_t> td;
                u32(td, static_cast<uint32_t>(fd.dts));
                append(traf_payload, fullbox("tfdt", 0, 0, td));
            } else {
                std::vector<uint8_t> td;
                u64(td, static_cast<uint64_t>(fd.dts));
                append(traf_payload, fullbox("tfdt", 1, 0, td));
            }
        } else if (fd.count == 0) {
            std::vector<uint8_t> td;
            u64(td, static_cast<uint64_t>(fd.dts));
            append(traf_payload, fullbox("tfdt", 1, 0, td));
        }
        const bool use_durations = opt.trun_durations_on_odd && (fi % 2 == 1) ||
                                   (md_ts != static_cast<uint32_t>(rate)) ||
                                   (opt.sample_duration_override != 0);
        auto make_trun = [&](int run_count, int run_first_au, bool has_data_offset, int64_t off,
                             bool durations) {
            if (opt.trun_spike) {
                std::vector<uint8_t> sp;
                u32(sp, 1000000);
                u32(sp, static_cast<uint32_t>(static_cast<int32_t>(off)));
                return truncate_box(fullbox("trun", static_cast<uint8_t>(opt.trun_version), 0x000001u, sp));
            }
            std::vector<uint8_t> tp;
            if (opt.one_trun_per_sample) {
                u32(tp, 1);
                if (opt.trun_extra_bytes) u32(tp, 0);
                return fullbox("trun", static_cast<uint8_t>(opt.trun_version), 0, tp);
            }
            if (opt.implicit_default_samples) {
                const uint32_t flags = has_data_offset ? 0x000001u : 0u;
                u32(tp, static_cast<uint32_t>(run_count));
                if (has_data_offset) u32(tp, static_cast<uint32_t>(static_cast<int32_t>(off)));
                if (opt.trun_extra_bytes) u32(tp, 0);
                return fullbox("trun", static_cast<uint8_t>(opt.trun_version), flags, tp);
            }
            const uint32_t flags = (has_data_offset ? 0x000001u : 0u) | 0x000200u | (durations ? 0x000100u : 0u);
            u32(tp, static_cast<uint32_t>(run_count));
            if (has_data_offset) u32(tp, static_cast<uint32_t>(static_cast<int32_t>(off)));
            for (int j = 0; j < run_count; ++j) {
                if (durations) {
                    const int64_t ga = grid_n0 + run_first_au + j;
                    uint32_t delta = static_cast<uint32_t>(ticks_for_au(ga + 1) - ticks_for_au(ga));
                    if (opt.sample_duration_override != 0) delta = opt.sample_duration_override;
                    u32(tp, delta);
                }
                u32(tp, static_cast<uint32_t>(au_sizes[run_first_au + j]));
            }
            if (opt.trun_extra_bytes) u32(tp, 0);
            return truncate_box(fullbox("trun", static_cast<uint8_t>(opt.trun_version), flags, tp));
        };
        if (fd.count == 0) {
            // duration-is-empty fragment: no trun samples at all
        } else if (opt.one_trun_per_sample) {
            for (int j = 0; j < fd.count; ++j) {
                append(traf_payload, make_trun(1, fd.first + j, false, 0, false));
            }
        } else if (opt.implicit_default_samples) {
            append(traf_payload, make_trun(fd.count, fd.first, opt.implicit_default_explicit_offset, data_offset,
                                           false));
        } else if (opt.split_truns && fd.count > 1) {
            const int k1 = fd.count / 2;
            const int k2 = fd.count - k1;
            append(traf_payload, make_trun(k1, fd.first, true, data_offset, use_durations));
            const bool second_off = opt.overlapping_split_truns;
            append(traf_payload, make_trun(k2, fd.first + k1, second_off, data_offset, use_durations));
        } else if (opt.multi_mdat && fd.count > 1) {
            const int k1 = fd.count / 2;
            const int k2 = fd.count - k1;
            int64_t bytes1 = 0;
            for (int j = 0; j < k1; ++j) bytes1 += au_sizes[fd.first + j];
            const int64_t gap_box = opt.multi_mdat_gap > 0 ? opt.multi_mdat_gap + 8 : 0;
            const int64_t mdat_hdr2 = opt.extended_mdat ? 16 : 8;
            (void)gap_box;
            append(traf_payload, make_trun(k1, fd.first, true, data_offset, use_durations));
            append(traf_payload, make_trun(k2, fd.first + k1, true, data_offset + bytes1 + gap_box + mdat_hdr2,
                                           use_durations));
        } else {
            append(traf_payload, make_trun(fd.count, fd.first, true, data_offset, use_durations));
        }
        (void)moof_off;
        std::vector<uint8_t> mp;
        append(mp, fullbox("mfhd", 0, 0, std::vector<uint8_t>{0, 0, 0, static_cast<uint8_t>(fi + 1)}));
        append(mp, box("traf", traf_payload));
        if (opt.extra_traf) append(mp, box("traf", {}));
        return box("moof", mp);
    };
    auto append_mdat = [&](std::vector<uint8_t>& outv, const std::vector<uint8_t>& payload) {
        if (opt.extended_mdat) {
            u32(outv, 1);
            raw(outv, "mdat");
            u64(outv, static_cast<uint64_t>(16 + payload.size()));
        } else {
            u32(outv, static_cast<uint32_t>(8 + payload.size()));
            raw(outv, "mdat");
        }
        outv.insert(outv.end(), payload.begin(), payload.end());
    };
    for (size_t fi = 0; fi < frag_start.size(); ++fi) {
        FragDesc fd;
        fd.first = frag_start[fi];
        fd.count = frag_count[fi];
        fd.dts = ticks_for_au(grid_n0 + fd.first);
        fd.duration = ticks_for_au(grid_n0 + fd.first + fd.count) - fd.dts;
        int64_t payload_len = 0;
        for (int j = 0; j < fd.count; ++j) payload_len += au_sizes[fd.first + j];
        std::vector<uint8_t> mdat_payload;
        mdat_payload.reserve(static_cast<size_t>(payload_len));
        for (int j = 0; j < fd.count; ++j) append(mdat_payload, f.aus[fd.first + j]);
        std::vector<uint8_t> mdat;
        if (opt.multi_mdat && fd.count > 1 && !opt.split_truns) {
            const int k1 = fd.count / 2;
            const int k2 = fd.count - k1;
            std::vector<uint8_t> p1, p2;
            for (int j = 0; j < k1; ++j) append(p1, f.aus[fd.first + j]);
            for (int j = 0; j < k2; ++j) append(p2, f.aus[fd.first + k1 + j]);
            append_mdat(mdat, p1);
            if (opt.multi_mdat_gap > 0) {
                std::vector<uint8_t> gap(static_cast<size_t>(opt.multi_mdat_gap + 8), 0);
                const uint32_t gs = static_cast<uint32_t>(opt.multi_mdat_gap + 8);
                gap[0] = static_cast<uint8_t>(gs >> 24);
                gap[1] = static_cast<uint8_t>(gs >> 16);
                gap[2] = static_cast<uint8_t>(gs >> 8);
                gap[3] = static_cast<uint8_t>(gs);
                std::memcpy(gap.data() + 4, opt.multi_mdat_gap_skip ? "skip" : "free", 4);
                mdat.insert(mdat.end(), gap.begin(), gap.end());
            }
            append_mdat(mdat, p2);
        } else {
            append_mdat(mdat, mdat_payload);
        }
        if (opt.unreferenced_trailing_mdat) {
            // H2: an unreferenced mdat after the referenced payload must not change the deterministic
            // fragment extent or LRU reload fields.
            append_mdat(mdat, std::vector<uint8_t>(16, 0));
        }
        fd.mdat = mdat;
        std::vector<uint8_t> placeholder = build_moof_for(fi, fd, 0, 0, 0);
        fd.moof_size = static_cast<int64_t>(placeholder.size());
        fd.total_size = fd.moof_size +
                        static_cast<int64_t>(opt.leading_mdat_boxes + opt.leading_free_between_moof_mdat) * 8 +
                        static_cast<int64_t>(mdat.size());
        frags.push_back(std::move(fd));
    }
    // sidx
    std::vector<uint8_t> sidx;
    std::vector<uint8_t> sidx_free;
    if (opt.with_sidx) {
        if (opt.sidx_leading_free) sidx_free = box("free", std::vector<uint8_t>(32, 0));
        const int64_t ept = opt.tfdt_bias;
        const int64_t frag_pad_box = opt.leading_fragment_padding > 0 ? opt.leading_fragment_padding + 8 : 0;
        int64_t skipped_empty_bytes = 0;
        if (opt.sidx_skip_empty_fragments) {
            for (const auto& fd : frags) {
                if (fd.duration != 0) break;
                skipped_empty_bytes += fd.total_size;
            }
        }
        const int64_t first_off = static_cast<int64_t>(sidx_free.size()) +
                                  static_cast<int64_t>(opt.leading_free_boxes) * 8 + frag_pad_box +
                                  skipped_empty_bytes;
        struct Ref { uint32_t size; int64_t dur; };
        std::vector<Ref> refs;
        if (opt.sidx_grouped) {
            uint64_t sz = 0;
            int64_t dur = 0;
            for (const auto& fd : frags) { sz += static_cast<uint64_t>(fd.total_size); dur += fd.duration; }
            if (sz <= 0x7FFFFFFFull) refs.push_back({static_cast<uint32_t>(sz), dur});
        } else if (opt.sidx_partial) {
            if (!frags.empty()) refs.push_back({static_cast<uint32_t>(frags[0].total_size), frags[0].duration});
        } else {
            for (const auto& fd : frags) {
                if (opt.sidx_skip_empty_fragments && fd.duration == 0) continue;
                int64_t dur = opt.sidx_understated ? 1 : fd.duration;
                refs.push_back({static_cast<uint32_t>(fd.total_size), dur});
            }
        }
        std::vector<uint8_t> sp;
        u32(sp, 1);  // reference_ID
        u32(sp, md_ts);
        int64_t written_first_off = opt.sidx_first_offset_override >= 0
                                        ? opt.sidx_first_offset_override
                                        : first_off;
        if (opt.sidx_v1) {
            u64(sp, static_cast<uint64_t>(ept));
            u64(sp, static_cast<uint64_t>(written_first_off));
        } else {
            u32(sp, static_cast<uint32_t>(ept));
            u32(sp, static_cast<uint32_t>(written_first_off));
        }
        u16(sp, 0);
        u16(sp, static_cast<uint16_t>(refs.size()));
        for (const auto& r : refs) {
            u32(sp, r.size);  // reference_type=0, size
            u32(sp, static_cast<uint32_t>(r.dur));
            u32(sp, 0x90000000u);  // starts_with_SAP=1, SAP_type=1
        }
        if (opt.sidx_pad_bytes > 0) sp.insert(sp.end(), static_cast<size_t>(opt.sidx_pad_bytes), 0);
        sidx = fullbox("sidx", opt.sidx_v1 ? 1 : 0, opt.sidx_flags, sp);
    }
    append(out, sidx);
    if (!sidx_free.empty()) append(out, sidx_free);
    for (int i = 0; i < opt.leading_free_boxes; ++i) {
        std::vector<uint8_t> fb;
        u32(fb, 8);
        raw(fb, "free");
        append(out, fb);
    }
    if (opt.leading_fragment_padding > 0) {
        const uint32_t box_size = static_cast<uint32_t>(opt.leading_fragment_padding + 8);
        if (static_cast<int64_t>(box_size) >= opt.leading_fragment_padding + 8) {
            std::vector<uint8_t> pad(static_cast<size_t>(box_size), 0);
            pad[0] = static_cast<uint8_t>(box_size >> 24);
            pad[1] = static_cast<uint8_t>(box_size >> 16);
            pad[2] = static_cast<uint8_t>(box_size >> 8);
            pad[3] = static_cast<uint8_t>(box_size);
            std::memcpy(pad.data() + 4, "free", 4);
            append(out, pad);
        }
    }
    // Now write fragments with actual absolute offsets.
    for (size_t fi = 0; fi < frags.size(); ++fi) {
        FragDesc& fd = frags[fi];
        const int64_t moof_off = static_cast<int64_t>(out.size());
        std::vector<uint8_t> probe = build_moof_for(fi, fd, 0, 0, 0);
        const int64_t moof_size = static_cast<int64_t>(probe.size());
        const int64_t extra_bytes =
            static_cast<int64_t>(opt.leading_mdat_boxes + opt.leading_free_between_moof_mdat) * 8;
        const int64_t mdat_hdr_len = opt.extended_mdat ? 16 : 8;
        const int64_t mdat_payload_start = moof_off + moof_size + extra_bytes + mdat_hdr_len;
        int64_t base_value = moof_off;
        int64_t data_offset = moof_size + extra_bytes + mdat_hdr_len;
        if (opt.explicit_base_offset && opt.explicit_base_negative) {
            base_value = mdat_payload_start + 16;
            data_offset = -16;
        }
        std::vector<uint8_t> moof = build_moof_for(fi, fd, moof_off, base_value, data_offset);
        const int64_t actual_mdat_start = moof_off + static_cast<int64_t>(moof.size()) + extra_bytes + mdat_hdr_len;
        if (au_ranges) {
            if (opt.multi_mdat && fd.count > 1 && !opt.split_truns) {
                const int k1 = fd.count / 2;
                const int k2 = fd.count - k1;
                int64_t bytes1 = 0;
                for (int j = 0; j < k1; ++j) bytes1 += au_sizes[fd.first + j];
                const int64_t gap_box = opt.multi_mdat_gap > 0 ? opt.multi_mdat_gap + 8 : 0;
                const int64_t mdat_hdr2 = opt.extended_mdat ? 16 : 8;
                for (int j = 0; j < fd.count; ++j) {
                    const int idx = fd.first + j;
                    int64_t base_off = actual_mdat_start;
                    if (j >= k1) {
                        base_off = actual_mdat_start + bytes1 + gap_box + mdat_hdr2;
                        const int idx0 = fd.first + k1;
                        const int64_t local_off = au_pos[idx] - au_pos[idx0];
                        au_ranges->push_back({base_off + local_off, base_off + local_off + au_sizes[idx]});
                    } else {
                        const int64_t local_off = au_pos[idx] - au_pos[fd.first];
                        au_ranges->push_back({base_off + local_off, base_off + local_off + au_sizes[idx]});
                    }
                }
                (void)k2;
            } else {
                for (int j = 0; j < fd.count; ++j) {
                    const int idx = fd.first + j;
                    const int64_t local_off = au_pos[idx] - au_pos[fd.first];
                    au_ranges->push_back({actual_mdat_start + local_off,
                                          actual_mdat_start + local_off + au_sizes[idx]});
                }
            }
        }
        append(out, moof);
        for (int eb = 0; eb < opt.leading_free_between_moof_mdat; ++eb) {
            std::vector<uint8_t> tiny;
            u32(tiny, 8);
            raw(tiny, "free");
            append(out, tiny);
        }
        for (int eb = 0; eb < opt.leading_mdat_boxes; ++eb) {
            std::vector<uint8_t> tiny;
            u32(tiny, 8);
            raw(tiny, "mdat");
            append(out, tiny);
        }
        append(out, fd.mdat);
        if (fi == 0 && opt.between_fragment_padding > 0) {
            const int64_t box_size = opt.between_fragment_padding + 8;
            std::vector<uint8_t> pad(static_cast<size_t>(box_size), 0);
            const uint32_t bs = static_cast<uint32_t>(box_size);
            pad[0] = static_cast<uint8_t>(bs >> 24);
            pad[1] = static_cast<uint8_t>(bs >> 16);
            pad[2] = static_cast<uint8_t>(bs >> 8);
            pad[3] = static_cast<uint8_t>(bs);
            std::memcpy(pad.data() + 4, "free", 4);
            append(out, pad);
        }
    }    return out;
}

struct Mp4BoxSpan {
    int64_t off = 0;
    int64_t end = 0;
    std::string type;
};

// H1/H2 test helper: deterministic top-level ISO-BMFF box spans (optionally filtered by 4cc).
inline std::vector<Mp4BoxSpan> mp4_top_level_boxes(const std::vector<uint8_t>& data,
                                                   const char* type_filter = nullptr) {
    std::vector<Mp4BoxSpan> out;
    const int64_t L = static_cast<int64_t>(data.size());
    int64_t pos = 0;
    while (pos + 8 <= L) {
        const uint32_t size32 = (static_cast<uint32_t>(data[static_cast<size_t>(pos)]) << 24) |
                                (static_cast<uint32_t>(data[static_cast<size_t>(pos + 1)]) << 16) |
                                (static_cast<uint32_t>(data[static_cast<size_t>(pos + 2)]) << 8) |
                                static_cast<uint32_t>(data[static_cast<size_t>(pos + 3)]);
        std::string ty(reinterpret_cast<const char*>(data.data() + pos + 4), 4);
        int64_t hdr = 8;
        int64_t size = size32;
        if (size32 == 1) {
            if (pos + 16 > L) break;
            uint64_t large = 0;
            for (int i = 0; i < 8; ++i) {
                large = (large << 8) | data[static_cast<size_t>(pos + 8 + i)];
            }
            if (large < 16 || large > static_cast<uint64_t>(L - pos)) break;
            size = static_cast<int64_t>(large);
            hdr = 16;
        } else if (size32 == 0) {
            size = L - pos;
        }
        if (size < hdr || size > L - pos) break;
        if (!type_filter || ty == type_filter) out.push_back({pos, pos + size, ty});
        pos += size;
    }
    return out;
}

// Test helper: insert a top-level 8-byte-header box of any type/payload at `at` (e.g., a free box with
// forged moof/mdat bytes between sidx and the first real fragment).
inline void mp4_insert_top_level_box(std::vector<uint8_t>& data, int64_t at, const char type[5],
                                     const std::vector<uint8_t>& payload) {
    if (at < 0 || at > static_cast<int64_t>(data.size())) return;
    std::vector<uint8_t> boxed;
    boxed.reserve(8 + payload.size());
    const uint32_t sz = static_cast<uint32_t>(8 + payload.size());
    boxed.push_back(static_cast<uint8_t>(sz >> 24));
    boxed.push_back(static_cast<uint8_t>(sz >> 16));
    boxed.push_back(static_cast<uint8_t>(sz >> 8));
    boxed.push_back(static_cast<uint8_t>(sz));
    for (int i = 0; i < 4; ++i) boxed.push_back(static_cast<uint8_t>(type[i]));
    boxed.insert(boxed.end(), payload.begin(), payload.end());
    data.insert(data.begin() + static_cast<ptrdiff_t>(at), boxed.begin(), boxed.end());
}

// H1 test helper: patch the sidx first_offset field (offset from the end of the sidx box). This can
// direct a hint into a free box or outside a physical fragment boundary without rebuilding the file.
inline bool mp4_patch_sidx_first_offset(std::vector<uint8_t>& data, int64_t first_off) {
    auto boxes = mp4_top_level_boxes(data, "sidx");
    if (boxes.empty()) return false;
    const int64_t off = boxes.front().off;
    if (off < 0 || off + 8 > static_cast<int64_t>(data.size())) return false;
    const uint32_t size32 = (static_cast<uint32_t>(data[static_cast<size_t>(off)]) << 24) |
                            (static_cast<uint32_t>(data[static_cast<size_t>(off + 1)]) << 16) |
                            (static_cast<uint32_t>(data[static_cast<size_t>(off + 2)]) << 8) |
                            static_cast<uint32_t>(data[static_cast<size_t>(off + 3)]);
    const int64_t hdr = size32 == 1 ? 16 : 8;
    const int64_t payload = off + hdr;
    if (payload + 24 > static_cast<int64_t>(data.size())) return false;
    const uint8_t version = data[static_cast<size_t>(payload)];
    if (version == 0) {
        const size_t p = static_cast<size_t>(payload + 16);
        const uint32_t v = static_cast<uint32_t>(first_off);
        data[p] = static_cast<uint8_t>(v >> 24);
        data[p + 1] = static_cast<uint8_t>(v >> 16);
        data[p + 2] = static_cast<uint8_t>(v >> 8);
        data[p + 3] = static_cast<uint8_t>(v);
        return true;
    }
    if (version == 1) {
        const size_t p = static_cast<size_t>(payload + 20);
        if (p + 8 > data.size()) return false;
        const uint64_t v = static_cast<uint64_t>(first_off);
        for (int i = 0; i < 8; ++i) data[p + static_cast<size_t>(i)] = static_cast<uint8_t>(v >> (56 - 8 * i));
        return true;
    }
    return false;
}

}  // namespace testmedia
