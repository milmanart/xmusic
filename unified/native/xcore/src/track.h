// One stream: compressed bytes (ByteStore), WebM index, Opus decoder and decoded PCM (original + instrumental).
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "bytestore.h"
#include "pcmstore.h"
#include "webm.h"
#include "xcore.h"

struct OpusDecoder;

namespace xc {

// State shared by an engine and its tracks (tracks may outlive the engine through API handles).
struct Shared {
    Retirer retirer;
    std::atomic<uint64_t> gen{0};          // audio callback generation
    std::atomic<bool> callback_idle{true}; // no audio callback can be running

    // Wakes the decoder thread (no-op once the engine is gone).
    void wake() {
        std::lock_guard<std::mutex> lk(wake_mu);
        if (wake_fn) wake_fn();
    }
    void set_wake(std::function<void()> fn) {
        std::lock_guard<std::mutex> lk(wake_mu);
        wake_fn = std::move(fn);
    }

private:
    std::mutex wake_mu;
    std::function<void()> wake_fn;
};

enum TrackRole : int { kRoleNone = 0, kRoleCurrent = 1, kRoleNext = 2 };

class Track {
public:
    static constexpr int64_t kSampleRate = 48000;
    static constexpr int64_t kPreroll = 3840;  // 80 ms of decoder pre-roll after a reset (RFC 7845)

    Track(int64_t id, std::shared_ptr<Shared> sh, int64_t content_length, int64_t index_end);
    ~Track();
    Track(const Track&) = delete;
    Track& operator=(const Track&) = delete;

    const int64_t id;

    // ---- network / control side (any thread) ----
    int feed(int64_t offset, const uint8_t* data, size_t len);
    bool next_fetch(int32_t max_len, int64_t* from, int64_t* to);
    void set_fetch_limit_ms(int64_t ms) { fetch_limit_ms_.store(ms, std::memory_order_relaxed); }
    void info(xc_track_info* out);
    size_t read_bytes(int64_t offset, uint8_t* dst, size_t len) const;
    int cluster_at(int64_t sample, int64_t* offset, int64_t* cluster_sample, int64_t* cluster_end);
    int64_t init_size();
    int inst_write(uint32_t epoch, int64_t first, const int16_t* pcm, size_t frames, bool host = false);
    uint32_t inst_reset(bool host = false);
    int64_t inst_ready_until(int64_t from, bool host = false);
    size_t orig_read(int64_t first, int16_t* dst, size_t frames);

    // ---- decoder thread ----
    // Decodes up to max_packets toward having [from, to) ready. Returns true if it did any work.
    bool decode_some(int64_t from, int64_t to, int max_packets);
    void evict(int64_t cursor);

    // ---- Focus host: no engine and no audio callback ----
    // Decodes toward [from, to) on the calling thread; returns the first sample in [from, to) still missing
    // (clipped to the track end once known; `to` when the range is complete or starts at/after the end).
    int64_t host_decode(int64_t from, int64_t to, int max_packets);
    // Frees decoded PCM outside [keep_from, keep_to); with no audio callback the pages are freed at once.
    void evict_range(int64_t keep_from, int64_t keep_to);
    // Test hook: marks a byte range as missing, as eviction of a long stream does.
    void forget_bytes_for_test(int64_t a, int64_t b);

    // ---- shared with the audio callback ----
    std::atomic<bool> ready{false};        // header parsed, stores initialized
    std::atomic<int64_t> end_samples{0};   // estimate until the last packet is decoded, then exact
    std::atomic<int64_t> playhead{0};
    std::atomic<int> role{kRoleNone};
    PcmStore orig;
    PcmStore inst;
    PcmStore host_inst;
    std::atomic<bool> host_inst_selected{false};

private:
    void try_header_locked();
    size_t cluster_for_sample_locked(int64_t s) const;
    int64_t cluster_start_locked(size_t i) const;
    bool ensure_parsed_locked(size_t i);

    std::shared_ptr<Shared> sh_;
    ByteStore bytes_;
    const int64_t index_end_;
    mutable std::mutex mu_;
    WebmHeader h_;
    std::atomic<bool> header_done_{false};
    bool error_ = false;
    std::string error_msg_;
    int64_t need_from_ = 0;
    int64_t need_to_ = 0;
    bool exact_end_ = false;
    std::atomic<int64_t> fetch_limit_ms_{0};
    std::mutex inst_mu_;
    uint32_t inst_epoch_ = 1;
    uint32_t host_inst_epoch_ = 1;

    // decoder state (decoder thread, under mu_)
    OpusDecoder* dec_ = nullptr;
    bool dec_valid_ = false;
    size_t dec_cluster_ = 0;
    size_t dec_packet_ = 0;
    int64_t dec_next_ = 0;
    int64_t discard_until_ = 0;
    std::vector<uint8_t> pkt_;
    std::vector<int16_t> pcm_;
};

}  // namespace xc
