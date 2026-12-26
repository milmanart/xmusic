#include "track.h"

#include <algorithm>
#include <climits>
#include <cmath>
#include <cstring>

#include "opus.h"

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
}  // namespace

Track::Track(int64_t id_, std::shared_ptr<Shared> sh, int64_t content_length, int64_t index_end)
    : id(id_), sh_(std::move(sh)), bytes_(content_length), index_end_(index_end) {
    need_from_ = 0;
    need_to_ = std::min(bytes_.length(), std::max(index_end_, kHeaderGuess));
    pcm_.resize(kMaxFrame * 2);
}

Track::~Track() {
    if (dec_) opus_decoder_destroy(dec_);
}

int Track::feed(int64_t offset, const uint8_t* data, size_t len) {
    if (offset < 0 || !data) return XC_ERR_ARG;
    bytes_.write(offset, data, len);
    if (!header_done_.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lk(mu_);
        if (!error_) try_header_locked();
    }
    sh_->wake();
    return error_ ? XC_ERR_FORMAT : XC_OK;
}

void Track::try_header_locked() {
    if (header_done_.load(std::memory_order_relaxed)) return;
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
        error_ = true;
        error_msg_ = err;
        return;
    }
    int e = 0;
    dec_ = opus_decoder_create(48000, h.channels, &e);
    if (!dec_ || e != OPUS_OK) {
        error_ = true;
        error_msg_ = "opus_decoder_create failed";
        return;
    }
    h_ = std::move(h);
    int64_t dur_ms = h_.duration_ms();
    if (dur_ms <= 0 && h_.have_cues && !h_.clusters.empty()) dur_ms = h_.clusters.back().time_ms + 60000;
    // Upper bound for the page table: Info duration + 10 s, or the file at >= 24 kbit/s.
    int64_t cap = dur_ms > 0 ? (dur_ms + 10000) * 48 : bytes_.length() * 8 / 24000 * 48000 + 48000;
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
        auto g = bytes_.first_gap(need_from_, std::max(need_to_, need_from_ + 1));
        if (g.first < g.second) {
            // Ask for a full chunk: the same request brings the first seconds of audio.
            *from = g.first;
            *to = std::min(L, g.first + std::max<int64_t>(max_len, g.second - g.first));
            return true;
        }
        return false;
    }
    if (h_.clusters.empty()) return false;
    const int64_t P = playhead.load(std::memory_order_relaxed);
    size_t ci = cluster_for_sample_locked(std::max<int64_t>(0, P - kFetchBack));
    int64_t start = h_.clusters[ci].offset;
    int64_t limit_end = h_.segment_end > 0 ? std::min(L, h_.segment_end) : L;
    const int64_t lim_ms = fetch_limit_ms_.load(std::memory_order_relaxed);
    const bool long_stream = L > kMaxResidentBytes;
    if (lim_ms > 0 || long_stream) {
        int64_t until = lim_ms > 0 ? lim_ms * 48 : P + kLongWindowAhead;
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

bool Track::decode_some(int64_t from, int64_t to, int max_packets) {
    if (!ready.load(std::memory_order_acquire)) return false;
    std::lock_guard<std::mutex> lk(mu_);
    if (error_ || !dec_ || h_.clusters.empty()) return false;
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
    if (role.load(std::memory_order_relaxed) == kRoleNext) {
        orig.evict_outside(0, 15 * kSampleRate, &sh_->retirer, &sh_->gen);
        return;
    }
    orig.evict_outside(cursor - kKeepBehind, cursor + kKeepAhead, &sh_->retirer, &sh_->gen);
    inst.evict_outside(cursor - kInstBehind, cursor + kInstAhead, &sh_->retirer, &sh_->gen);
    host_inst.evict_outside(cursor - kInstBehind, cursor + kInstAhead, &sh_->retirer, &sh_->gen);
    if (bytes_.length() > kMaxResidentBytes) {
        std::lock_guard<std::mutex> lk(mu_);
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
    out->error = error_ ? XC_ERR_FORMAT : 0;
    out->sample_rate = 48000;
    out->channels = h_.channels;
    out->pre_skip = h_.pre_skip;
    out->clusters = static_cast<int32_t>(h_.clusters.size());
    out->duration_samples = out->header_ready ? end_samples.load(std::memory_order_relaxed) : 0;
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
    if (!header_done_.load(std::memory_order_relaxed) || h_.clusters.empty()) return XC_ERR_STATE;
    size_t i = cluster_for_sample_locked(sample);
    *offset = h_.clusters[i].offset;
    *cluster_sample = cluster_start_locked(i);
    *cluster_end = i + 1 < h_.clusters.size() ? h_.clusters[i + 1].offset : h_.segment_end;
    return XC_OK;
}

int64_t Track::init_size() {
    std::lock_guard<std::mutex> lk(mu_);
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
