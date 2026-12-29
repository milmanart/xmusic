// Decoded PCM of one track (s16 stereo) in 1-second pages with per-20 ms readiness flags.
// Writers (decoder thread / instrumental receiver) take a mutex; the audio callback reads lock-free:
// it checks a block's ready flag (acquire) and then reads the page pointer. Evicted pages are cleared
// first and freed only after the audio callback has run twice more (see Retirer).
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <vector>

#include "intervals.h"

namespace xc {

// Defers frees until the audio callback can no longer hold a pointer to the memory.
class Retirer {
public:
    void retire(std::function<void()> fn, uint64_t gen) {
        std::lock_guard<std::mutex> lk(mu_);
        q_.push_back({gen, std::move(fn)});
    }
    // Frees entries retired at least two callback generations ago (or all of them if no callback runs).
    void collect(uint64_t gen, bool callback_idle) {
        std::vector<std::function<void()>> run;
        {
            std::lock_guard<std::mutex> lk(mu_);
            auto it = q_.begin();
            while (it != q_.end()) {
                if (callback_idle || gen >= it->first + 2) {
                    run.push_back(std::move(it->second));
                    it = q_.erase(it);
                } else {
                    ++it;
                }
            }
        }
        for (auto& f : run) f();
    }
    ~Retirer() { collect(~0ull, true); }

private:
    std::mutex mu_;
    std::vector<std::pair<uint64_t, std::function<void()>>> q_;
};

class PcmStore {
public:
    static constexpr int kChannels = 2;
    static constexpr int64_t kBlock = 960;           // 20 ms at 48 kHz
    static constexpr int64_t kPage = 48000;          // 1 s, 50 blocks
    static constexpr int64_t kBlocksPerPage = kPage / kBlock;

    PcmStore() = default;
    PcmStore(const PcmStore&) = delete;
    PcmStore& operator=(const PcmStore&) = delete;
    ~PcmStore();

    // Allocates the page table for `capacity` frames. Must be called once before any other use.
    void init(int64_t capacity);
    bool initialized() const { return inited_.load(std::memory_order_acquire); }
    int64_t capacity() const { return capacity_; }

    // ---- writers ----
    // Writes interleaved stereo frames into previously unwritten gaps in [start, start + frames);
    // already-published frames remain immutable until eviction.
    bool write(int64_t start, const int16_t* pcm, int64_t frames);
    // Validation-gated write: validate(ctx) runs under the store writer lock immediately before mutation;
    // a false result leaves the store untouched and linearizes nothing.
    bool write_if(int64_t start, const int16_t* pcm, int64_t frames, bool (*validate)(void*), void* ctx);
    // Exact end of the track once known: the last partial block becomes ready when written up to `end`.
    void set_end(int64_t end);
    void evict_outside(int64_t keep_from, int64_t keep_to, Retirer* r, uint64_t gen);
    void evict_outside(int64_t keep_from, int64_t keep_to, Retirer* r, const std::atomic<uint64_t>* gen_src);
    // Validation-gated eviction: when the store is initialized, validate(ctx) runs under the store writer lock
    // immediately before any page mutation; false aborts without touching the store. Returns the validate result
    // (true when the store is not initialized and no mutation is needed).
    bool evict_outside_if(int64_t keep_from, int64_t keep_to, Retirer* r, const std::atomic<uint64_t>* gen_src,
                          bool (*validate)(void*), void* ctx);
    void clear(Retirer* r, uint64_t gen);
    void clear(Retirer* r, const std::atomic<uint64_t>* gen_src);
    // First frame in [from, to) that is not written (to if all are).
    int64_t first_missing(int64_t from, int64_t to);
    // Thread-safe read under wmu_: zero-fills out-of-bounds [<0 or >=end_) if all in-bounds frames are written.
    bool read_if_ready(int64_t pos, int64_t frames, int16_t* dst);

    // ---- audio callback (lock-free) ----
    // Number of contiguous ready frames starting at pos, up to max.
    int64_t ready_run(int64_t pos, int64_t max) const;
    // Copies frames (all must be ready) into dst (interleaved stereo).
    void read(int64_t pos, int64_t frames, int16_t* dst) const;

    int64_t bytes() const { return bytes_.load(std::memory_order_relaxed); }

private:
    bool write_locked(int64_t start, const int16_t* pcm, int64_t frames);
    void update_blocks(int64_t a, int64_t b);  // writer lock held

    std::atomic<bool> inited_{false};
    int64_t capacity_ = 0;
    int64_t end_ = 0;  // writer lock
    size_t pages_n_ = 0;
    std::unique_ptr<std::atomic<int16_t*>[]> pages_;
    std::unique_ptr<std::atomic<uint8_t>[]> ready_;
    size_t blocks_n_ = 0;
    std::mutex wmu_;
    IntervalSet written_;
    std::atomic<int64_t> bytes_{0};
};

}  // namespace xc
