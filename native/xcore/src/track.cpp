#include "track.h"

#include <algorithm>
#include <climits>
#include <cmath>
#include <cstring>

#include "opus.h"
#include "aac_mf_decoder.h"

namespace xc {

namespace {
constexpr int64_t kHeaderGuess = 64 * 1024;
constexpr int64_t kFetchBack = 4800;                 // fetch from the cluster 100 ms before the playhead
constexpr int64_t kKeepBehind = 30 * 48000;          // decoded original kept behind the playhead
constexpr int64_t kKeepAhead = 60 * 48000;           // ... and ahead (after backward seeks)
constexpr int64_t kInstBehind = 1 * 48000;           // instrumental: played audio is dropped
constexpr int64_t kInstAhead = 20 * 48000;
constexpr int64_t kMaxResidentBytes = 48ll << 20;    // long streams keep only a window of compressed bytes
constexpr int64_t kLongWindowBehind = 60 * 48000;
constexpr int64_t kLongWindowAhead = 300 * 48000;
constexpr int kMaxFrame = 5760;                      // 120 ms at 48 kHz
constexpr int64_t kMaxResourceBytes = 8ll << 30;     // MP4-enabled addressable stream resource cap
constexpr int64_t kMaxFrames24h = 24ll * 3600 * 48000;

int64_t safe_mp4_resource_length(int64_t len) {
    // Must run before ByteStore construction: avoids length+page overflow and page-table allocation for an
    // oversized MP4-enabled resource.
    if (len <= 0 || len > kMaxResourceBytes) return 0;
    return len;
}

bool track_checked_add(int64_t a, int64_t b, int64_t* out) {
    if ((b > 0 && a > INT64_MAX - b) || (b < 0 && a < INT64_MIN - b)) return false;
    *out = a + b;
    return true;
}

// Converts a source-frame count to media ticks (nearest) with checked quotient/remainder arithmetic.
bool track_src_to_ticks(int64_t src_frames, uint32_t timescale, int64_t rate, int64_t* out) {
    if (!out || timescale == 0 || rate <= 0 || src_frames < 0) return false;
    const int64_t q = src_frames / rate;
    const int64_t r = src_frames % rate;
    if (q > INT64_MAX / static_cast<int64_t>(timescale)) return false;
    const int64_t qv = q * static_cast<int64_t>(timescale);
    const int64_t rv = r * static_cast<int64_t>(timescale);
    int64_t add = rv / rate;
    if ((rv % rate) * 2 >= rate) ++add;
    if (qv > INT64_MAX - add) return false;
    *out = qv + add;
    return true;
}
}  // namespace

Track::Track(int64_t id_, std::shared_ptr<Shared> sh, int64_t content_length, int64_t index_end, bool allow_mp4)
    : id(id_),
      sh_(std::move(sh)),
      bytes_(allow_mp4 ? safe_mp4_resource_length(content_length) : content_length),
      index_end_(index_end),
      allow_mp4_(allow_mp4) {
    if (allow_mp4 && (content_length <= 0 || content_length > kMaxResourceBytes)) {
        error_ = true;
        error_code_ = XC_ERR_FORMAT;
        error_msg_ = "MP4 stream resource exceeds 8 GiB";
    }
    need_from_ = 0;
    need_to_ = std::min(bytes_.length(), std::max(index_end_, kHeaderGuess));
    pcm_.resize(kMaxFrame * 2);
}

Track::~Track() {
    if (dec_) opus_decoder_destroy(dec_);
}

void Track::mark_error_locked(int code, const char* msg) {
    if (!error_) {
        error_ = true;
        error_code_ = code;
        error_msg_ = msg ? msg : "track error";
    }
}

int Track::feed(int64_t offset, const uint8_t* data, size_t len) {
    if (offset < 0 || !data) return XC_ERR_ARG;
    int rc = XC_OK;
    {
        std::lock_guard<std::mutex> lk(mu_);
        if (!error_) {
            bytes_.write(offset, data, len);
            if (!header_done_.load(std::memory_order_acquire)) try_header_locked();
            if (!error_ && kind_.load(std::memory_order_acquire) == kKindMp4 &&
                bytes_.resident() > kMaxResidentBytes) {
                // H-E: keep resident pages within the compressed working-set cap in every role (pre-ready box
                // scan, linear fragment walk, preload and long-stream playback). The retained interval always
                // includes the just-fed range, so feed() can never evict the page it just wrote.
                const int64_t L = bytes_.length();
                const int64_t fed_a = std::max<int64_t>(0, offset);
                const int64_t fed_len = static_cast<int64_t>(
                    std::min<size_t>(len, static_cast<size_t>(std::max<int64_t>(0, L - fed_a))));
                const int64_t fed_b = fed_a + fed_len;
                int64_t keep_a = fed_a, keep_b = std::max(fed_b, fed_a + 1);
                bool have_span = false;
                constexpr int64_t kMargin = 8ll << 20;  // covers a max 4 MiB moof plus split fills/metadata
                const int64_t cap = kMaxResidentBytes - ByteStore::kPage;
                if (header_done_.load(std::memory_order_acquire)) {
                    int64_t P = playhead.load(std::memory_order_relaxed);
                    if (P < 0) P = 0;
                    if (P > kMaxFrames24h) P = kMaxFrames24h;
                    const Mp4Info& mi = mp4_.info();
                    const int64_t lead = mi.lead_silence_frames48;
                    const int64_t mediaP = P > lead ? P - lead : 0;
                    const int64_t rate = mi.sample_rate > 0 ? mi.sample_rate : 48000;
                    const int64_t preroll = (4 * 1024 * 48000 + rate - 1) / rate + 1088;
                    int64_t a = 0, b = 0;
                    int64_t from_f = mediaP > kLongWindowBehind ? mediaP - kLongWindowBehind : 0;
                    int64_t to_f = std::min<int64_t>(kMaxFrames24h, mediaP + kLongWindowAhead);
                    bool span_ok = mp4_.au_byte_span(bytes_, from_f, to_f, &a, &b) && b > a;
                    // H-E: if the 60 s behind + 300 s ahead span exceeds the byte cap, shrink the ahead window
                    // (or drop the behind segment) around the current preroll rather than clamping only the end
                    // in a way that lets feed() evict the range it just wrote.
                    if (span_ok && b - a > cap) {
                        from_f = mediaP > preroll ? mediaP - preroll : 0;
                        to_f = std::min<int64_t>(kMaxFrames24h, mediaP + kLongWindowAhead);
                        for (int iter = 0; iter < 24; ++iter) {
                            if (!mp4_.au_byte_span(bytes_, from_f, to_f, &a, &b) || b <= a) {
                                span_ok = false;
                                break;
                            }
                            if (b - a <= cap) break;
                            const int64_t mid = from_f + (to_f - from_f) / 2;
                            if (mid <= from_f) break;
                            to_f = mid;
                        }
                        span_ok = span_ok && b > a && b - a <= cap;
                    }
                    if (span_ok) {
                        keep_a = a;
                        keep_b = b;
                        have_span = true;
                    }
                }
                if (!have_span) {
                    keep_a = fed_a;
                    keep_b = std::max(fed_b, fed_a + 1);
                }
                if (fed_b > fed_a) {
                    const int64_t union_a = std::min(keep_a, fed_a);
                    const int64_t union_b = std::max(keep_b, fed_b);
                    if (union_b - union_a <= cap || !have_span) {
                        keep_a = union_a;
                        keep_b = union_b;
                    }
                }
                if (keep_b - keep_a > cap) {
                    // Anchor the bounded window on the just-fed range so newest data is never evicted.
                    int64_t start = fed_a > kMargin ? fed_a - kMargin : 0;
                    if (start + cap < fed_b) start = fed_b > cap ? fed_b - cap : 0;
                    if (start + cap > L) start = std::max<int64_t>(0, L - cap);
                    keep_a = start;
                    keep_b = std::min(L, start + cap);
                } else {
                    const int64_t extra = cap - (keep_b - keep_a);
                    int64_t want_a = std::max<int64_t>(0, keep_a - std::min<int64_t>(kMargin, extra));
                    int64_t want_b = std::min(L, keep_b + std::min<int64_t>(kMargin, extra - (keep_a - want_a)));
                    if (want_b - want_a > cap) want_b = std::min(L, want_a + cap);
                    if (want_b < keep_b) {
                        want_b = keep_b;
                        want_a = std::max<int64_t>(0, want_b - cap);
                    }
                    // Prefer the computed playhead span when the just-fed range does not fit at its margin;
                    // next_fetch's byte-capped window keeps normal requests inside that span.
                    if (!(fed_a >= want_a && fed_b <= want_b)) {
                        if (std::max(want_b, fed_b) - std::min(want_a, fed_a) <= cap) {
                            want_a = std::min(want_a, fed_a);
                            want_b = std::max(want_b, fed_b);
                        }
                    }
                    keep_a = want_a;
                    keep_b = want_b;
                }
                bytes_.evict_outside(keep_a, keep_b);
            }
        }
        rc = error_ ? (error_code_ ? error_code_ : XC_ERR_FORMAT) : XC_OK;
    }
    sh_->wake();
    return rc;
}

void Track::try_header_locked() {
    if (header_done_.load(std::memory_order_relaxed) || error_) return;
    const int64_t L = bytes_.length();
    if (L <= 0) {
        mark_error_locked(XC_ERR_FORMAT, "stream too short");
        return;
    }
    if (L < 4) {
        // Keep waiting if the caller can still feed more bytes up to the declared length; otherwise invalid.
        need_from_ = 0;
        need_to_ = L;
        return;
    }
    if (!bytes_.has(0, 4)) {
        need_from_ = 0;
        need_to_ = std::min(L, std::max<int64_t>(index_end_, kHeaderGuess));
        if (need_to_ <= 0) need_to_ = L;
        return;
    }
    uint8_t magic[4];
    if (!bytes_.read(0, magic, 4)) {
        need_from_ = 0;
        need_to_ = std::min(L, std::max<int64_t>(index_end_, kHeaderGuess));
        return;
    }
    const bool ebml = magic[0] == 0x1A && magic[1] == 0x45 && magic[2] == 0xDF && magic[3] == 0xA3;
    if (!ebml && allow_mp4_) {
        Need sn;
        int s = Mp4Index::sniff(bytes_, sn);
        if (s < 0) {
            if (sn.valid()) {
                need_from_ = sn.from;
                need_to_ = sn.to;
            } else {
                mark_error_locked(XC_ERR_FORMAT, "mp4 sniff");
            }
            return;
        }
        if (s == 0) {
            mark_error_locked(XC_ERR_FORMAT, "not WebM or MP4");
            return;
        }
        kind_.store(kKindMp4, std::memory_order_release);
        try_header_mp4_locked();
        return;
    }
    // WebM path (also used for host-only tracks where MP4 is disabled).
    kind_.store(kKindWebm, std::memory_order_release);
    WebmHeader h;
    int64_t nf = 0, nt = 0;
    std::string err;
    ParseResult r = parse_header(bytes_, &h, &nf, &nt, &err);
    if (r == ParseResult::NeedBytes) {
        need_from_ = nf;
        need_to_ = nt;
        return;
    }
    if (r == ParseResult::Error) {
        mark_error_locked(XC_ERR_FORMAT, err.c_str());
        return;
    }
    int e = 0;
    dec_ = opus_decoder_create(48000, h.channels, &e);
    if (!dec_ || e != OPUS_OK) {
        mark_error_locked(XC_ERR_FORMAT, "opus_decoder_create failed");
        return;
    }
    h_ = std::move(h);
    int64_t dur_ms = h_.duration_ms();
    if (dur_ms <= 0 && h_.have_cues && !h_.clusters.empty()) {
        int64_t t = h_.clusters.back().time_ms;
        if (t > kMaxFrames24h / 48) t = kMaxFrames24h / 48;
        dur_ms = t + 60000;
    }
    if (dur_ms > kMaxFrames24h / 48) dur_ms = kMaxFrames24h / 48;
    // Upper bound for the page table: Info duration + 10 s, or the file at >= 24 kbit/s (checked, capped).
    int64_t cap = 0;
    if (dur_ms > 0) {
        cap = (dur_ms + 10000) * 48;
    } else if (bytes_.length() > kMaxFrames24h / 16) {
        cap = kMaxFrames24h + 10 * 48000;
    } else {
        cap = bytes_.length() * 16 + 48000;
    }
    if (cap > kMaxFrames24h + 10 * 48000) cap = kMaxFrames24h + 10 * 48000;
    orig.init(cap);
    inst.init(cap);
    host_inst.init(cap);
    int64_t est = dur_ms > 0 ? dur_ms * 48 - h_.pre_skip : cap;
    // Round the estimated end up to a whole 20 ms mixer block. Otherwise a track whose duration is not block
    // aligned leaves its last block without all 960 samples, PcmStore never marks it ready, and playback
    // stalls at the end instead of firing TRACK_ENDED (Neon, 30.11.2026).
    if (est > 0) est = (est + 959) / 960 * 960;
    end_samples.store(std::max<int64_t>(est, 1), std::memory_order_release);
    header_done_.store(true, std::memory_order_release);
    ready.store(true, std::memory_order_release);
}

bool Track::try_header_mp4_locked() {
    Need need;
    for (;;) {
        ReadResult r = mp4_.parse(bytes_, need);
        if (r == ReadResult::NeedBytes) {
            if (!need.valid()) {
                mark_error_locked(XC_ERR_FORMAT, "mp4 need");
                return false;
            }
            need_from_ = need.from;
            need_to_ = need.to;
            return false;
        }
        if (r == ReadResult::Ready) break;
        mark_error_locked(XC_ERR_FORMAT, (r == ReadResult::Unsupported) ? "unsupported MP4 audio" : "invalid MP4 audio");
        return false;
    }
    const Mp4Info& mi = mp4_.info();
    if (mi.object_type != 2 || mi.sample_rate < 8000 || mi.sample_rate > 48000 ||
        (mi.channels != 1 && mi.channels != 2) || mi.asc_len < 2 || mi.asc_len > 256 || mi.timescale == 0) {
        mark_error_locked(XC_ERR_FORMAT, "unsupported AAC configuration");
        return false;
    }
    aac_lead_frames_ = mi.lead_silence_frames48;
    const bool exact = mp4_.presentation_length_exact();
    const int64_t exact_media = mp4_.media_frames48();
    aac_length_proven_ = exact && exact_media > 0;
    aac_media_frames_ = aac_length_proven_ ? exact_media : 0;
    int64_t cap = 0;
    if (aac_length_proven_) {
        if (aac_lead_frames_ > kMaxFrames24h - aac_media_frames_) {
            mark_error_locked(XC_ERR_FORMAT, "presentation too long");
            return false;
        }
        const int64_t exact_total = aac_lead_frames_ + aac_media_frames_;
        cap = exact_total + 10 * 48000;
    } else {
        // Safe upper bound for an unknown fragmented presentation length (M-C): allow down to ~1.5 kbit/s
        // (L*256, still clamped to 24 h) so low-bitrate/silent fragmented AAC does not hit a premature PCM
        // capacity error. This is a capacity bound only; TrackInfo reports the provisional mvhd/mehd/sidx
        // duration until exact EOF publication.
        const int64_t L = bytes_.length();
        int64_t bound = 48000;
        if (L > 0) {
            if (L > kMaxFrames24h / 256) bound = kMaxFrames24h;
            else bound = L * 256 + 48000;
        }
        if (bound < exact_media + 10 * 48000 && exact_media > 0 && exact_media < kMaxFrames24h) {
            bound = exact_media + 10 * 48000;
        }
        cap = bound;
    }
    if (cap > kMaxFrames24h) cap = kMaxFrames24h;
    if (cap < PcmStore::kBlock * 2) cap = PcmStore::kBlock * 2;
    orig.init(cap);
    inst.init(cap);
    host_inst.init(cap);
    int64_t est = aac_length_proven_ ? aac_lead_frames_ + aac_media_frames_ : cap;
    if (est > cap) est = cap;
    if (est > 0) est = (est + 959) / 960 * 960;
    end_samples.store(std::max<int64_t>(est, 1), std::memory_order_release);
    header_done_.store(true, std::memory_order_release);
    ready.store(true, std::memory_order_release);
    return true;
}

int64_t Track::cluster_start_locked(size_t i) const {
    const Cluster& c = h_.clusters[i];
    if (c.parsed && !c.packets.empty()) return c.packets.front().start;
    return sample_start(c.time_ms, 48.0L, h_.pre_skip);
}

size_t Track::cluster_for_sample_locked(int64_t s) const {
    const auto& cl = h_.clusters;
    if (cl.empty()) return 0;
    size_t lo = 0, hi = cl.size();
    while (hi - lo > 1) {
        size_t mid = (lo + hi) / 2;
        if (cluster_start_locked(mid) <= s) lo = mid;
        else hi = mid;
    }
    return lo;
}

bool Track::ensure_parsed_locked(size_t i) {
    if (i >= h_.clusters.size()) return false;
    Cluster& c = h_.clusters[i];
    if (c.parsed) return true;
    if (c.end == 0) {
        if (!cluster_end_from_store(bytes_, h_, &c)) {
            // Unknown size (or header bytes missing): bounded by the next cluster or the segment.
            if (!bytes_.has(c.offset, c.offset + 12)) return false;
            c.end = (i + 1 < h_.clusters.size()) ? h_.clusters[i + 1].offset : h_.segment_end;
        }
    }
    if (c.end <= c.offset) {
        c.parsed = true;
        return true;
    }
    if (!bytes_.has(c.offset, c.end)) return false;
    std::vector<uint8_t> buf(static_cast<size_t>(c.end - c.offset));
    if (!bytes_.read(c.offset, buf.data(), buf.size())) return false;
    parse_cluster(buf.data(), buf.size(), h_, &c);
    // No Cues: the next cluster starts where this one ends.
    if (!h_.have_cues && i + 1 == h_.clusters.size() && c.end < h_.segment_end) {
        Cluster n;
        n.offset = c.end;
        // Inverse of sample_start: a sample position maps back to the block timecode with +pre_skip. This is
        // not a double-add — sample_start adds pre_skip once when it goes forward again.
        n.time_ms = c.packets.empty() ? c.time_ms : (c.packets.back().start + c.packets.back().frames + h_.pre_skip) / 48;
        h_.clusters.push_back(n);
    }
    return true;
}

bool Track::next_fetch_mp4_locked(int32_t max_len, int64_t* from, int64_t* to) {
    const int64_t L = bytes_.length();
    const int64_t maxl = max_len > 0 ? max_len : 256 * 1024;
    auto emit_gap = [&](int64_t a, int64_t b) -> bool {
        if (a < 0 || b > L || a >= b) return false;
        auto g = bytes_.first_gap(a, b);
        if (g.first >= g.second) return false;
        *from = g.first;
        int64_t cap = std::min<int64_t>(L, std::min<int64_t>(g.second, g.first + maxl));
        if (cap <= *from) cap = std::min<int64_t>(L, *from + 1);
        *to = cap;
        return *to > *from;
    };
    // 1. Explicit missing parse/AU range from the decoder/parser (full range checked for the real first gap,
    // so a prefilled AU prefix longer than max_len still exposes the missing suffix).
    if (mp4_need_to_ > mp4_need_from_) {
        if (emit_gap(mp4_need_from_, std::min<int64_t>(L, mp4_need_to_))) return true;
        mp4_need_from_ = mp4_need_to_ = 0;
    }
    const Mp4Info& mi = mp4_.info();
    int64_t P = playhead.load(std::memory_order_relaxed);
    if (P < 0) P = 0;
    if (P > kMaxFrames24h) P = kMaxFrames24h;
    const int64_t lead = mi.lead_silence_frames48;
    const int64_t mediaP = P > lead ? P - lead : 0;
    const int64_t rate = mi.sample_rate > 0 ? mi.sample_rate : 48000;
    const int64_t preroll = (4 * 1024 * 48000 + rate - 1) / rate + 1088;
    const int64_t lookahead = (3 * 1024 * 48000 + rate - 1) / rate + 512;
    const bool proven = aac_length_proven_;
    const int64_t proven_end = aac_media_frames_;
    const int64_t lim_ms = fetch_limit_ms_.load(std::memory_order_relaxed);
    const bool long_stream = L > kMaxResidentBytes;
    auto clamp_limit = [&](int64_t f) -> int64_t {
        if (f < 0) f = 0;
        if (proven && f > proven_end + lookahead) f = proven_end + lookahead;
        if (f > kMaxFrames24h) f = kMaxFrames24h;
        return f;
    };
    int64_t cur_from = 0, cur_to = 0;
    if (lim_ms > 0) {
        cur_from = 0;
        int64_t lim_frames = kMaxFrames24h;
        if (lim_ms <= kMaxFrames24h / 48) lim_frames = lim_ms * 48;
        cur_to = lim_frames;
        // Never use an unproven mvhd/sidx estimate as a hard fetch ceiling (H11): only a proven edit/table
        // length bounds the preload window.
        if (proven) cur_to = std::min(cur_to, proven_end + lookahead);
    } else if (long_stream) {
        cur_from = std::max<int64_t>(0, mediaP - preroll);
        cur_to = mediaP + kLongWindowAhead;
        if (proven) cur_to = std::min(cur_to, proven_end + lookahead);
    } else {
        cur_from = std::max<int64_t>(0, mediaP - preroll);
        if (proven) cur_to = proven_end + lookahead;
        else cur_to = mediaP + kLongWindowAhead;
    }
    cur_to = clamp_limit(cur_to);
    if (cur_to < cur_from) cur_to = cur_from;
    if (long_stream && cur_to > cur_from) {
        // H-E: cap the long-stream prefetch window by compressed bytes so feed() eviction never discards
        // pages that the current fetch window still expects. Leave headroom for metadata/moofs and page 0.
        const int64_t byte_limit = kMaxResidentBytes - (8ll << 20) - ByteStore::kPage;
        for (int iter = 0; iter < 24 && cur_to > cur_from; ++iter) {
            int64_t a = 0, b = 0;
            if (!mp4_.au_byte_span(bytes_, cur_from, cur_to, &a, &b)) break;
            if (b - a <= byte_limit) break;
            const int64_t mid = cur_from + (cur_to - cur_from) / 2;
            if (mid <= cur_from) break;
            cur_to = mid;
        }
    }
    auto probe_window = [&](int64_t from_f, int64_t to_f, bool* terminal) -> bool {
        *terminal = false;
        if (to_f <= from_f) return false;
        int64_t mo = -1, me = -1;
        Need n;
        ReadResult r = mp4_.first_missing(bytes_, from_f, to_f, &mo, &me, n);
        if (r == ReadResult::NeedBytes) {
            if (n.valid() && n.to > n.from && n.to <= L) {
                mp4_need_from_ = n.from;
                mp4_need_to_ = n.to;
                if (emit_gap(n.from, n.to)) return true;
            }
            return false;
        }
        if (r == ReadResult::Invalid || r == ReadResult::Unsupported) {
            mark_error_locked(XC_ERR_STATE, "MP4 read-ahead failed");
            *terminal = true;
            return false;
        }
        if (r != ReadResult::Ready) return false;
        if (mo >= 0) return emit_gap(mo, me);
        return false;
    };
    // 2. Current preroll/decode window first.
    bool terminal = false;
    if (probe_window(cur_from, cur_to, &terminal)) return true;
    if (terminal) return false;
    // 3. For long streams, backfill the 60 s behind window only after the current preroll window is present.
    if (long_stream && lim_ms <= 0) {
        const int64_t back_from = mediaP > kLongWindowBehind ? mediaP - kLongWindowBehind : 0;
        const int64_t back_to = cur_from;
        if (back_to > back_from) {
            if (probe_window(back_from, back_to, &terminal)) return true;
        }
    }
    return false;
}

bool Track::next_fetch(int32_t max_len, int64_t* from, int64_t* to) {
    if (max_len <= 0) max_len = 256 * 1024;
    std::lock_guard<std::mutex> lk(mu_);
    if (error_) return false;
    const int64_t L = bytes_.length();
    auto emit = [&](IntervalSet::Range g) {
        *from = g.first;
        *to = std::min(g.second, g.first + max_len);
        return true;
    };
    if (!header_done_.load(std::memory_order_relaxed)) {
        int64_t range_to = std::max(need_to_, need_from_ + 1);
        if (range_to > L) range_to = L;
        if (range_to <= need_from_) return false;
        auto g = bytes_.first_gap(need_from_, range_to);
        if (g.first < g.second) {
            *from = g.first;
            int64_t cap = std::min<int64_t>(L, std::min<int64_t>(g.second, g.first + max_len));
            if (cap <= *from) cap = std::min<int64_t>(L, *from + 1);
            *to = cap;
            return *to > *from;
        }
        return false;
    }
    if (kind_.load(std::memory_order_acquire) == kKindMp4) return next_fetch_mp4_locked(max_len, from, to);
    if (h_.clusters.empty()) return false;
    const int64_t P = playhead.load(std::memory_order_relaxed);
    size_t ci = cluster_for_sample_locked(std::max<int64_t>(0, P - kFetchBack));
    int64_t start = h_.clusters[ci].offset;
    int64_t limit_end = h_.segment_end > 0 ? std::min(L, h_.segment_end) : L;
    const int64_t lim_ms = fetch_limit_ms_.load(std::memory_order_relaxed);
    const bool long_stream = L > kMaxResidentBytes;
    if (lim_ms > 0 || long_stream) {
        int64_t lim_frames = kMaxFrames24h;
        if (lim_ms > 0 && lim_ms <= kMaxFrames24h / 48) lim_frames = lim_ms * 48;
        int64_t until = 0;
        if (!track_checked_add(lim_ms > 0 ? lim_frames : P, lim_ms > 0 ? 0 : kLongWindowAhead, &until)) {
            until = kMaxFrames24h;
        }
        size_t cj = cluster_for_sample_locked(until);
        if (cj + 1 < h_.clusters.size()) limit_end = std::min(limit_end, h_.clusters[cj + 1].offset);
    }
    auto g = bytes_.first_gap(start, limit_end);
    if (g.first < g.second) return emit(g);
    if (lim_ms > 0) return false;
    // Everything from the playhead on is here: fill in the beginning (whole song in RAM, a few MB).
    int64_t back_from = long_stream ? h_.clusters[cluster_for_sample_locked(std::max<int64_t>(0, P - kLongWindowBehind))].offset : 0;
    g = bytes_.first_gap(back_from, start);
    if (g.first < g.second) return emit(g);
    // Trailing bytes after the last cluster (Tags etc.) are not needed.
    return false;
}

void Track::publish_aac_end_locked(int64_t exact) {
    if (exact_end_) return;
    exact_end_ = true;
    if (exact < 1) exact = 1;
    orig.set_end(exact);
    inst.set_end(exact);
    host_inst.set_end(exact);
    end_samples.store(exact, std::memory_order_release);
}

bool Track::ensure_silence_locked(int64_t from, int64_t to, int64_t lead, bool* done) {
    // Fills leading empty-edit silence from the containing mixer block boundary so the block across the
    // lead/media join is complete after a cold non-grid seek (H12).
    if (done) *done = false;
    if (lead <= 0 || from >= lead) return true;
    int64_t need = orig.first_missing(from, to);
    if (need >= to) {
        if (done) *done = true;
        return true;
    }
    if (need >= lead) return true;
    const int64_t block_start = (need / PcmStore::kBlock) * PcmStore::kBlock;
    int64_t rounded_to = to;
    if (to <= INT64_MAX - PcmStore::kBlock) {
        rounded_to = ((to + PcmStore::kBlock - 1) / PcmStore::kBlock) * PcmStore::kBlock;
    }
    const int64_t e = std::min<int64_t>(lead, rounded_to);
    int64_t s = block_start;
    std::vector<int16_t> zeros(48000 * 2, 0);
    while (s < e) {
        const int64_t n = std::min<int64_t>(e - s, 48000);
        if (!orig.write(s, zeros.data(), n)) break;
        s += n;
    }
    if (done) *done = (orig.first_missing(from, to) >= to);
    return true;
}

bool Track::decode_some_mp4_locked(int64_t from, int64_t to, int max_packets, DecoderContext* ctx) {
    try {
        if (!ctx) {
            // Worker failure / missing context is a late typed track error, never silence-ready or a crash.
            mark_error_locked(XC_ERR_STATE, "decoder context unavailable");
            return false;
        }
        const Mp4Info& mi = mp4_.info();
        const int64_t end = end_samples.load(std::memory_order_relaxed);
        to = std::min(to, end);
        from = std::max<int64_t>(0, from);
        if (from >= to) return false;
        int64_t need = orig.first_missing(from, to);
        if (need >= to) return false;
        const int64_t lead = mi.lead_silence_frames48;
        if (lead > 0 && need < lead) {
            bool done = false;
            ensure_silence_locked(from, to, lead, &done);
            if (done) return true;
            need = orig.first_missing(from, to);
            if (need >= to) return true;
        }
        if (need < lead) return false;
        const int64_t block_start_track = (need / PcmStore::kBlock) * PcmStore::kBlock;
        const int64_t media_target = block_start_track > lead ? block_start_track - lead : 0;
        // If the target block crosses the lead/media join, fill the silence prefix from its block start.
        if (lead > 0 && block_start_track < lead) {
            int64_t s = block_start_track;
            std::vector<int16_t> zeros(static_cast<size_t>(std::min<int64_t>(lead - s, 48000)) * 2, 0);
            while (s < lead) {
                const int64_t n = std::min<int64_t>(lead - s, 48000);
                if (!orig.write(s, zeros.data(), n)) break;
                s += n;
            }
        }
        AacConfig cfg;
        cfg.sample_rate = mi.sample_rate;
        cfg.channels = mi.channels;
        std::memcpy(cfg.asc, mi.asc, mi.asc_len);
        cfg.asc_len = mi.asc_len;
        const bool exact_length = aac_length_proven_ && aac_media_frames_ > 0;
        const int64_t ctx_presentation_frames = exact_length ? aac_media_frames_ : 0;
        if (!ctx->configured()) {
            std::string err;
            if (!ctx->configure(cfg, mi.trim_start_ticks, mi.timescale, ctx_presentation_frames, &err)) {
                mark_error_locked(ctx->error_kind() == DecoderErrorKind::Runtime ? XC_ERR_STATE : XC_ERR_FORMAT,
                                  err.empty() ? "AAC configure failed" : err.c_str());
                return false;
            }
        }
        bool need_reset = false;
        if (ctx->instance_id() != aac_ctx_instance_) {
            // M4: a newly bound/recreated context must reset and relocate from preroll.
            aac_ctx_instance_ = ctx->instance_id();
            need_reset = true;
        }
        if (!aac_dec_valid_ || aac_stream_done_) {
            need_reset = true;
        } else if (aac_next_out48_ < 0) {
            if (block_start_track != aac_discard_below_) need_reset = true;
        } else if (need < aac_next_out48_ || need > aac_next_out48_ + 2 * kSampleRate) {
            // orig.first_missing reports exact written frames (not block-rounded readiness), so any need
            // before the produced cursor is a real backward hole and must reset immediately (L-D).
            need_reset = true;
        }
        if (need_reset) {
            ctx->reset();
            aac_dec_valid_ = false;
            aac_stream_done_ = false;
            aac_pending_au_ = false;
            aac_next_out48_ = -1;
            aac_discard_below_ = block_start_track;
            const int64_t rate = mi.sample_rate;
            // Preroll before the presentation target on the absolute media timeline (retains pre-trim AUs and
            // filter/MFT history, H13).
            int64_t preroll_ticks = 0;
            if (!track_src_to_ticks(4 * 1024 + 128, mi.timescale, rate, &preroll_ticks)) {
                mark_error_locked(XC_ERR_FORMAT, "preroll overflow");
                return false;
            }
            int64_t media_block_ticks = 0;
            if (!mp4_frames48_to_ticks(media_target, mi.timescale, &media_block_ticks)) {
                mark_error_locked(XC_ERR_FORMAT, "tick overflow");
                return false;
            }
            int64_t target_tick = 0;
            if (!track_checked_add(mi.trim_start_ticks, media_block_ticks, &target_tick)) {
                mark_error_locked(XC_ERR_FORMAT, "tick overflow");
                return false;
            }
            const int64_t start_tick = target_tick > preroll_ticks ? target_tick - preroll_ticks : 0;
            AccessUnit au;
            Need n;
            for (;;) {
                ReadResult r = mp4_.locate_media_tick(bytes_, start_tick, au, n);
                if (r == ReadResult::NeedBytes) {
                    if (n.valid()) {
                        mp4_need_from_ = n.from;
                        mp4_need_to_ = n.to;
                    }
                    return false;
                }
                if (r != ReadResult::Ready) {
                    mark_error_locked(r == ReadResult::Unsupported ? XC_ERR_FORMAT : XC_ERR_STATE,
                                      mp4_.last_error().empty() ? "mp4 locate failed" : mp4_.last_error().c_str());
                    return false;
                }
                break;
            }
            aac_au_ = au;
            const int64_t ord = mp4_.last_au_ordinal();
            aac_au_src_pos_ = ord >= 0 ? ord * 1024 : -1;
            aac_pending_au_ = true;
            aac_dec_valid_ = true;
        }
        int done = 0;
        bool wrote = false;
        bool write_failed = false;
        if (max_packets <= 0) max_packets = 1;
        const int64_t rate = mi.sample_rate;
        bool force_finish = false;
        int64_t stop_tick = 0;
        if (exact_length) {
            int64_t media_ticks = 0;
            int64_t end_tick = 0;
            if (!mp4_frames48_to_ticks(aac_media_frames_, mi.timescale, &media_ticks) ||
                !track_checked_add(mi.trim_start_ticks, media_ticks, &end_tick)) {
                mark_error_locked(XC_ERR_FORMAT, "edit boundary overflow");
                return false;
            }
            int64_t lookahead_ticks = 0;
            if (!track_src_to_ticks(3 * 1024 + 256, mi.timescale, rate, &lookahead_ticks) ||
                !track_checked_add(end_tick, lookahead_ticks, &stop_tick)) {
                mark_error_locked(XC_ERR_FORMAT, "edit boundary overflow");
                return false;
            }
        }
        auto write_chunk = [&](const std::vector<int16_t>& chunk, int64_t start_frame) -> bool {
            if (chunk.empty()) return false;
            const int64_t track_start = lead + start_frame;
            const int64_t frames = static_cast<int64_t>(chunk.size() / 2);
            int64_t ws = std::max(track_start, aac_discard_below_);
            const int64_t cap = orig.capacity();
            if (track_start + frames > cap) write_failed = true;  // unproven presentation exceeded safe capacity
            int64_t we = std::min<int64_t>(track_start + frames, cap);
            if (ws < 0) ws = 0;
            bool w = false;
            if (we > ws) {
                if (!orig.write(ws, chunk.data() + (ws - track_start) * 2, we - ws)) write_failed = true;
                else w = true;
            }
            if (track_start + frames > aac_next_out48_) aac_next_out48_ = track_start + frames;
            return w;
        };
        auto finish_decode = [&](bool* ok) -> bool {
            *ok = false;
            if (!aac_stream_done_) {
                aac_pcm_chunk_.clear();
                int64_t start = 0;
                bool got = false;
                if (!ctx->finish(aac_pcm_chunk_, &start, &got)) {
                    mark_error_locked(ctx->error_kind() == DecoderErrorKind::Runtime ? XC_ERR_STATE : XC_ERR_FORMAT,
                                      ctx->error().empty() ? "MF drain failed" : ctx->error().c_str());
                    return false;
                }
                aac_stream_done_ = true;
                if (got) wrote = write_chunk(aac_pcm_chunk_, start) || wrote;
                if (write_failed) {
                    mark_error_locked(XC_ERR_STATE, "decoded presentation exceeds PCM capacity");
                    return false;
                }
                int64_t exact = 0;
                if (exact_length) {
                    const int64_t expected = lead + aac_media_frames_;
                    if (aac_next_out48_ < expected) {
                        mark_error_locked(XC_ERR_FORMAT, "media shorter than presentation/edit length");
                        return false;
                    }
                    exact = expected;
                } else {
                    if (aac_next_out48_ <= 0) {
                        mark_error_locked(XC_ERR_FORMAT, "no decoded audio at EOF");
                        return false;
                    }
                    if (aac_next_out48_ > orig.capacity()) {
                        mark_error_locked(XC_ERR_STATE, "decoded presentation exceeds PCM capacity");
                        return false;
                    }
                    exact = aac_next_out48_;
                }
                if (exact <= 0) {
                    mark_error_locked(XC_ERR_FORMAT, "empty presentation");
                    return false;
                }
                publish_aac_end_locked(exact);
            }
            *ok = true;
            return true;
        };
        while (done < max_packets && !force_finish) {
            if (!aac_pending_au_) {
                AccessUnit au_next;
                Need n;
                ReadResult r = mp4_.next(bytes_, au_next, n);
                if (r == ReadResult::NeedBytes) {
                    if (n.valid()) {
                        mp4_need_from_ = n.from;
                        mp4_need_to_ = n.to;
                    }
                    break;
                }
                if (r == ReadResult::End) {
                    bool ok = false;
                    finish_decode(&ok);
                    if (!ok) return false;
                    break;
                }
                if (r != ReadResult::Ready) {
                    mark_error_locked(r == ReadResult::Unsupported ? XC_ERR_FORMAT : XC_ERR_STATE,
                                      mp4_.last_error().empty() ? "mp4 next failed" : mp4_.last_error().c_str());
                    return false;
                }
                aac_au_ = au_next;
                const int64_t ord = mp4_.last_au_ordinal();
                aac_au_src_pos_ = ord >= 0 ? ord * 1024 : -1;
                aac_pending_au_ = true;
            }
            const AccessUnit& au = aac_au_;
            if (exact_length && au.dts > stop_tick) {
                // Stop at the proven edit boundary with bounded filter/MFT lookahead, drain once, publish end.
                force_finish = true;
                break;
            }
            if (!bytes_.has(au.offset, au.offset + static_cast<int64_t>(au.size))) {
                mp4_need_from_ = au.offset;
                mp4_need_to_ = au.offset + static_cast<int64_t>(au.size);
                break;
            }
            aac_au_bytes_.resize(au.size);
            if (!bytes_.read(au.offset, aac_au_bytes_.data(), au.size)) {
                mp4_need_from_ = au.offset;
                mp4_need_to_ = au.offset + static_cast<int64_t>(au.size);
                break;
            }
            aac_pcm_chunk_.clear();
            int64_t start = 0;
            bool got = false;
            if (!ctx->decode_au(aac_au_bytes_.data(), au.size, au.dts, au.duration, mi.timescale, aac_au_src_pos_,
                                aac_pcm_chunk_, &start, &got)) {
                mark_error_locked(ctx->error_kind() == DecoderErrorKind::Runtime ? XC_ERR_STATE : XC_ERR_FORMAT,
                                  ctx->error().empty() ? "AAC decode failed" : ctx->error().c_str());
                return false;
            }
            if (got && !aac_pcm_chunk_.empty()) {
                wrote = write_chunk(aac_pcm_chunk_, start) || wrote;
            }
            if (write_failed) {
                mark_error_locked(XC_ERR_STATE, "decoded presentation exceeds PCM capacity");
                return false;
            }
            aac_pending_au_ = false;
            ++done;
            if (exact_length) {
                const int64_t expected = lead + aac_media_frames_;
                if (aac_next_out48_ >= expected) {
                    force_finish = true;
                    break;
                }
            } else if (aac_next_out48_ >= 0 && aac_next_out48_ >= to + 2 * PcmStore::kBlock) {
                break;
            }
        }
        if (force_finish) {
            bool ok = false;
            finish_decode(&ok);
            if (!ok) return false;
        }
        return done > 0 || wrote;
    } catch (const std::bad_alloc&) {
        mark_error_locked(XC_ERR_STATE, "allocation failure in decoder");
        return false;
    } catch (...) {
        mark_error_locked(XC_ERR_STATE, "exception in decoder");
        return false;
    }
}

bool Track::decode_some(int64_t from, int64_t to, int max_packets, DecoderContext* ctx) {
    if (!ready.load(std::memory_order_acquire)) return false;
    std::lock_guard<std::mutex> lk(mu_);
    if (error_) return false;
    if (kind_.load(std::memory_order_acquire) == kKindMp4) {
        return decode_some_mp4_locked(from, to, max_packets, ctx);
    }
    if (!dec_ || h_.clusters.empty()) return false;
    const int64_t end = end_samples.load(std::memory_order_relaxed);
    to = std::min(to, end);
    from = std::max<int64_t>(0, from);
    if (from >= to) return false;
    int64_t need = orig.first_missing(from, to);
    if (need >= to) return false;

    const bool sequential = dec_valid_ && dec_next_ <= need && need - dec_next_ <= 2 * kSampleRate;
    if (!sequential) {
        // The mixer reads whole 20 ms blocks, so output must start at (or before) the start of the block that
        // holds `need`; the pre-roll is counted back from there.
        const int64_t block_start = need / PcmStore::kBlock * PcmStore::kBlock;
        int64_t target = block_start - kPreroll;
        size_t ci = 0, pi = 0;
        int64_t discard = INT64_MIN;
        if (target > 0) {
            ci = cluster_for_sample_locked(target);
            if (!ensure_parsed_locked(ci)) return false;
            // Cue times are only a hint: if this cluster's first packet starts after the target, the pre-roll
            // begins in the previous cluster (step back until a packet covers the target).
            while (ci > 0 && (h_.clusters[ci].packets.empty() || h_.clusters[ci].packets.front().start > target)) {
                --ci;
                if (!ensure_parsed_locked(ci)) return false;
            }
            const auto& pk = h_.clusters[ci].packets;
            if (!pk.empty()) {
                auto it = std::upper_bound(pk.begin(), pk.end(), target,
                                           [](int64_t v, const OpusPacket& p) { return v < p.start; });
                pi = it == pk.begin() ? 0 : static_cast<size_t>(it - pk.begin()) - 1;
                discard = std::min(block_start, pk[pi].start + kPreroll);
            }
        } else if (!ensure_parsed_locked(0)) {
            return false;
        }
        opus_decoder_ctl(dec_, OPUS_RESET_STATE);
        dec_valid_ = true;
        dec_cluster_ = ci;
        dec_packet_ = pi;
        const auto& pk0 = h_.clusters[ci].packets;
        dec_next_ = pk0.empty() ? cluster_start_locked(ci) : pk0[pi].start;
        discard_until_ = discard;
    }

    int done = 0;
    const int ch = h_.channels;
    while (done < max_packets) {
        if (dec_cluster_ >= h_.clusters.size()) break;
        if (!ensure_parsed_locked(dec_cluster_)) break;  // bytes not here yet
        Cluster& cl = h_.clusters[dec_cluster_];
        if (dec_packet_ >= cl.packets.size()) {
            ++dec_cluster_;
            dec_packet_ = 0;
            continue;
        }
        const OpusPacket& pk = cl.packets[dec_packet_];
        // Bytes evicted (long streams) or not fetched yet: wait for the loader instead of decoding silence.
        if (pk.size > 0 && !bytes_.has(pk.offset, pk.offset + pk.size)) break;
        pkt_.resize(pk.size);
        int n = -1;
        if (pk.size > 0 && bytes_.read(pk.offset, pkt_.data(), pk.size))
            n = opus_decode(dec_, pkt_.data(), static_cast<opus_int32>(pk.size), pcm_.data(), kMaxFrame, 0);
        if (n < 0) {  // corrupt packet: keep the timeline moving with silence
            n = std::min(pk.frames, kMaxFrame);
            std::memset(pcm_.data(), 0, static_cast<size_t>(n) * 2 * sizeof(int16_t));
        } else if (ch == 1) {
            for (int i = n - 1; i >= 0; --i) {
                pcm_[2 * i + 1] = pcm_[i];
                pcm_[2 * i] = pcm_[i];
            }
        }
        int64_t s = pk.start;
        if (std::llabs(s - dec_next_) <= 48) s = dec_next_;
        int64_t keep = std::max<int64_t>(0, n - pk.trim_end);
        int64_t ws = std::max<int64_t>(s, std::max<int64_t>(discard_until_, 0));
        if (ws < s + keep) orig.write(ws, pcm_.data() + (ws - s) * 2, s + keep - ws);
        dec_next_ = s + n;
        ++dec_packet_;
        ++done;

        const bool last_cluster = dec_cluster_ + 1 == h_.clusters.size() && (h_.have_cues || cl.end >= h_.segment_end);
        if (last_cluster && dec_packet_ == cl.packets.size() && !exact_end_) {
            exact_end_ = true;
            int64_t exact = std::max<int64_t>(1, s + keep);
            end_samples.store(exact, std::memory_order_release);
            orig.set_end(exact);
            inst.set_end(exact);
            host_inst.set_end(exact);
        }
        if (dec_next_ >= to) break;
    }
    return done > 0;
}

void Track::forget_bytes_for_test(int64_t a, int64_t b) { bytes_.forget(a, b); }

bool Track::has_error() const {
    std::lock_guard<std::mutex> lk(mu_);
    return error_;
}

int64_t Track::host_decode(int64_t from, int64_t to, int max_packets) {
    if (from < 0) from = 0;
    if (to <= from) return to;
    if (!ready.load(std::memory_order_acquire)) return from;
    if (max_packets <= 0) max_packets = 64;
    int64_t end = end_samples.load(std::memory_order_acquire);
    if (from >= end) return to;
    // decode_some stops by itself when the needed bytes are missing (it never writes silence over a hole).
    while (decode_some(from, to, max_packets)) {
    }
    end = end_samples.load(std::memory_order_acquire);  // may have become exact while decoding
    if (from >= end) return to;
    return orig.first_missing(from, std::min(to, end));
}

void Track::evict_range(int64_t keep_from, int64_t keep_to) {
    if (!ready.load(std::memory_order_acquire)) return;
    if (keep_to < keep_from) std::swap(keep_from, keep_to);
    orig.evict_outside(keep_from, keep_to, &sh_->retirer, &sh_->gen);
    inst.evict_outside(keep_from, keep_to, &sh_->retirer, &sh_->gen);
    host_inst.evict_outside(keep_from, keep_to, &sh_->retirer, &sh_->gen);
    // A host track has no audio callback that could still hold a page pointer: free them right away.
    sh_->retirer.collect(sh_->gen.load(std::memory_order_acquire), true);
}

void Track::evict(int64_t cursor) {
    if (!ready.load(std::memory_order_acquire)) return;
    if (cursor < 0) cursor = 0;
    if (cursor > kMaxFrames24h) cursor = kMaxFrames24h;
    if (role.load(std::memory_order_relaxed) == kRoleNext) {
        orig.evict_outside(0, 15 * kSampleRate, &sh_->retirer, &sh_->gen);
        return;
    }
    orig.evict_outside(cursor - kKeepBehind, cursor + kKeepAhead, &sh_->retirer, &sh_->gen);
    inst.evict_outside(cursor - kInstBehind, cursor + kInstAhead, &sh_->retirer, &sh_->gen);
    host_inst.evict_outside(cursor - kInstBehind, cursor + kInstAhead, &sh_->retirer, &sh_->gen);
    if (bytes_.length() > kMaxResidentBytes) {
        std::lock_guard<std::mutex> lk(mu_);
        if (kind_.load(std::memory_order_acquire) == kKindMp4) {
            // Long AAC streams keep a 60 s behind / 300 s ahead compressed window around the media playhead
            // (track timeline minus leading edit silence, H12), bounded by the 48 MiB threshold.
            const int64_t lead = mp4_.info().lead_silence_frames48;
            const int64_t media_cursor = cursor > lead ? cursor - lead : 0;
            int64_t a = 0, b = 0;
            const int64_t from_f = media_cursor > kLongWindowBehind ? media_cursor - kLongWindowBehind : 0;
            const int64_t to_f = media_cursor + kLongWindowAhead;
            if (mp4_.au_byte_span(bytes_, from_f, to_f, &a, &b)) {
                if (b > a + kMaxResidentBytes) b = a + kMaxResidentBytes;
                bytes_.evict_outside(a, b);
            }
            return;
        }
        if (h_.clusters.empty()) return;
        int64_t a = h_.clusters[cluster_for_sample_locked(std::max<int64_t>(0, cursor - kLongWindowBehind))].offset;
        size_t cj = cluster_for_sample_locked(cursor + kLongWindowAhead);
        int64_t b = cj + 1 < h_.clusters.size() ? h_.clusters[cj + 1].offset : bytes_.length();
        bytes_.evict_outside(a, b);  // never drops page 0 (header)
    }
}

void Track::info(xc_track_info* out) {
    std::memset(out, 0, sizeof(*out));
    std::lock_guard<std::mutex> lk(mu_);
    out->header_ready = header_done_.load(std::memory_order_relaxed) ? 1 : 0;
    out->error = error_ ? (error_code_ ? error_code_ : XC_ERR_FORMAT) : 0;
    out->sample_rate = 48000;
    if (kind_.load(std::memory_order_acquire) == kKindMp4) {
        out->channels = mp4_.info().channels;
        out->pre_skip = 0;
        out->clusters = 0;
    } else {
        out->channels = h_.channels;
        out->pre_skip = h_.pre_skip;
        out->clusters = static_cast<int32_t>(h_.clusters.size());
    }
    int64_t reported_end = out->header_ready ? end_samples.load(std::memory_order_relaxed) : 0;
    if (out->header_ready && kind_.load(std::memory_order_acquire) == kKindMp4 && !aac_length_proven_ &&
        !exact_end_) {
        // M-C: report the provisional mvhd/mehd/sidx duration while capacity end_samples remains a safe
        // sentinel for decode/mixer completion until EOF.
        const Mp4Info& mi = mp4_.info();
        if (mi.presentation_frames48 > 0) {
            const int64_t provisional = mi.lead_silence_frames48 + mi.presentation_frames48;
            if (provisional > 0 && provisional <= kMaxFrames24h) reported_end = provisional;
        }
    }
    out->duration_samples = reported_end;
    out->content_length = bytes_.length();
    out->bytes_resident = bytes_.resident();
    out->pcm_bytes = orig.bytes() + inst.bytes() + host_inst.bytes();
    int64_t p = playhead.load(std::memory_order_relaxed);
    out->decoded_until = out->header_ready ? orig.first_missing(p, end_samples.load()) : p;
}

size_t Track::read_bytes(int64_t offset, uint8_t* dst, size_t len) const {
    return bytes_.read(offset, dst, len) ? len : 0;
}

int Track::cluster_at(int64_t sample, int64_t* offset, int64_t* cluster_sample, int64_t* cluster_end) {
    std::lock_guard<std::mutex> lk(mu_);
    if (kind_.load(std::memory_order_acquire) == kKindMp4) return XC_ERR_STATE;
    if (!header_done_.load(std::memory_order_relaxed) || h_.clusters.empty()) return XC_ERR_STATE;
    size_t i = cluster_for_sample_locked(sample);
    *offset = h_.clusters[i].offset;
    *cluster_sample = cluster_start_locked(i);
    *cluster_end = i + 1 < h_.clusters.size() ? h_.clusters[i + 1].offset : h_.segment_end;
    return XC_OK;
}

int64_t Track::init_size() {
    std::lock_guard<std::mutex> lk(mu_);
    if (kind_.load(std::memory_order_acquire) == kKindMp4) return 0;
    return header_done_.load(std::memory_order_relaxed) ? h_.first_cluster : 0;
}

int Track::inst_write(uint32_t epoch, int64_t first, const int16_t* pcm, size_t frames, bool host) {
    if (first < 0 || frames == 0 || pcm == nullptr || frames > static_cast<size_t>(INT64_MAX)) return XC_ERR_ARG;
    int64_t count = static_cast<int64_t>(frames);
    if (first > INT64_MAX - count) return XC_ERR_ARG;
    std::lock_guard<std::mutex> lk(inst_mu_);
    if (epoch != (host ? host_inst_epoch_ : inst_epoch_)) return XC_ERR_STATE;
    if (!ready.load(std::memory_order_acquire)) return XC_ERR_STATE;
    auto& store = host ? host_inst : inst;
    const int64_t end = end_samples.load(std::memory_order_acquire);
    const int64_t cap = store.capacity();
    const int64_t bound = (end > 0 && end < cap) ? end : cap;
    if (bound <= 0 || first >= bound) return XC_ERR_ARG;
    if (count > bound - first) count = bound - first;
    return store.write(first, pcm, count) ? XC_OK : XC_ERR_ARG;
}

uint32_t Track::inst_reset(bool host) {
    std::lock_guard<std::mutex> lk(inst_mu_);
    auto& epoch = host ? host_inst_epoch_ : inst_epoch_;
    auto& store = host ? host_inst : inst;
    if (ready.load(std::memory_order_acquire)) store.clear(&sh_->retirer, &sh_->gen);
    if (host) host_inst_selected.store(false, std::memory_order_relaxed);
    return ++epoch;
}

int64_t Track::inst_ready_until(int64_t from, bool host) {
    if (!ready.load(std::memory_order_acquire)) return from;
    auto& store = host ? host_inst : inst;
    return store.first_missing(from, end_samples.load(std::memory_order_acquire));
}

size_t Track::orig_read(int64_t first, int16_t* dst, size_t frames) {
    if (!ready.load(std::memory_order_acquire) || !dst || frames == 0) return 0;
    return orig.read_if_ready(first, static_cast<int64_t>(frames), dst) ? frames : 0;
}

}  // namespace xc
