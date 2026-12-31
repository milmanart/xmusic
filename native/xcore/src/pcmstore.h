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
#include <new>
#include <vector>

#include "intervals.h"

namespace xc {

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
// Deterministic pause point at the start of synchronized retirement collection (before any callback
// generation/idle state is sampled), used by the concurrent start/eviction/collection regression.
void retirer_test_collect_gate_arm(bool on);
bool retirer_test_collect_gate_wait_entered(int timeout_ms);
void retirer_test_collect_gate_release();
bool retirer_test_collect_gate_entered();
void retirer_test_collect_gate_reach();
// Inject retirement-batch allocation failure in the next eligible collect() call.
void retirer_test_fail_batch_alloc(int count);
int retirer_test_fail_batch_alloc_remaining();
bool retirer_test_take_fail_batch_alloc();
// Deterministic barrier after readiness observation on a specific page instance and before copying its
// PCM, used by the 960-frame ready / evict / 480-frame replacement regression.
void pcmstore_test_read_ready_gate_arm(bool on);
bool pcmstore_test_read_ready_gate_wait_entered(int timeout_ms);
void pcmstore_test_read_ready_gate_release();
bool pcmstore_test_read_ready_gate_entered();
// Deterministic pause point in lock-free ready_run() after loading a page pointer and before reading its
// readiness mask, used to prove the stopped-device control path uses the writer-lock-protected query.
void pcmstore_test_ready_run_gate_arm(bool on);
bool pcmstore_test_ready_run_gate_wait_entered(int timeout_ms);
void pcmstore_test_ready_run_gate_release();
bool pcmstore_test_ready_run_gate_entered();
#endif

// Defers frees until the audio callback can no longer hold a pointer to the memory.
class Retirer {
public:
    void retire(std::function<void()> fn, uint64_t gen) {
        std::lock_guard<std::mutex> lk(mu_);
        q_.push_back({gen, std::move(fn)});
    }
    // Callback inactivity state is coordinated under the same mutex used for retirement/collection, so a
    // collector can never apply a stale idle observation taken before playback started.
    void set_callback_idle(bool idle) {
        std::lock_guard<std::mutex> lk(mu_);
        callback_idle_ = idle;
    }
    bool callback_idle() const {
        std::lock_guard<std::mutex> lk(mu_);
        return callback_idle_;
    }
    // Sample the authoritative callback generation and the synchronized idle state while selecting the
    // retirement batch under mu_. Frees entries retired at least two callback generations ago, or all of
    // them when no audio callback can be running. Allocation/callback failure is contained: the queue is
    // never partially mutated on allocation failure and no exception escapes into worker unwinding.
    void collect(const std::atomic<uint64_t>* gen_src) noexcept {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        retirer_test_collect_gate_reach();
#endif
        std::vector<std::function<void()>> run;
        try {
            std::lock_guard<std::mutex> lk(mu_);
            const uint64_t gen = gen_src ? gen_src->load(std::memory_order_acquire) : 0;
            const bool idle = callback_idle_;
            size_t count = 0;
            for (const auto& ent : q_) {
                if (idle || gen >= ent.first + 2) ++count;
            }
            if (count == 0) return;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            if (retirer_test_take_fail_batch_alloc()) throw std::bad_alloc();
#endif
            run.reserve(count);  // allocate before moving/erasing any queued callback
            auto it = q_.begin();
            while (it != q_.end()) {
                if (idle || gen >= it->first + 2) {
                    run.push_back(std::move(it->second));
                    it = q_.erase(it);
                } else {
                    ++it;
                }
            }
        } catch (...) {
            return;
        }
        run_callbacks(run);
    }
    // Explicit foreground/host collection: an external idle hint can never override an actively running
    // callback; the synchronized internal state still requires the two-generation grace period.
    void collect(uint64_t gen, bool callback_idle_hint) noexcept {
        std::vector<std::function<void()>> run;
        try {
            std::lock_guard<std::mutex> lk(mu_);
            const bool idle = callback_idle_hint && callback_idle_;
            size_t count = 0;
            for (const auto& ent : q_) {
                if (idle || gen >= ent.first + 2) ++count;
            }
            if (count == 0) return;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            if (retirer_test_take_fail_batch_alloc()) throw std::bad_alloc();
#endif
            run.reserve(count);
            auto it = q_.begin();
            while (it != q_.end()) {
                if (idle || gen >= it->first + 2) {
                    run.push_back(std::move(it->second));
                    it = q_.erase(it);
                } else {
                    ++it;
                }
            }
        } catch (...) {
            return;
        }
        run_callbacks(run);
    }
    // Final teardown drain: execute every queued callback regardless of generation/idle without any
    // allocation (queue storage is swapped into a stack vector, callbacks run outside the lock). Used by
    // Engine destruction so a failed allocating collectors cannot strand grace nodes/track references.
    void drain_all() noexcept {
        std::vector<std::pair<uint64_t, std::function<void()>>> pending;
        {
            std::lock_guard<std::mutex> lk(mu_);
            pending.swap(q_);
        }
        for (auto& ent : pending) {
            if (!ent.second) continue;
            try {
                ent.second();
            } catch (...) {
            }
        }
    }
    ~Retirer() { drain_all(); }

private:
    static void run_callbacks(std::vector<std::function<void()>>& run) noexcept {
        for (auto& f : run) {
            if (!f) continue;
            try {
                f();
            } catch (...) {
            }
        }
    }
    mutable std::mutex mu_;
    bool callback_idle_ = true;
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
    // Writer-lock-protected readiness query for the stopped-device control path: page retirement/collection
    // may free pages immediately when no callback is active, so the pointer must stay owned under wmu_.
    int64_t ready_run_locked(int64_t pos, int64_t max) const;
    // Copies frames (all must be ready) into dst (interleaved stereo).
    void read(int64_t pos, int64_t frames, int16_t* dst) const;
    struct Page;  // internal immutable PCM page instance (published atomically with per-page readiness)
    // Callback-safe readiness+copy: observes readiness and copies from the exact immutable page instance
    // bound during observation (never reloads pages_ between validation and copy). Returns frames copied.
    int64_t read_ready(int64_t pos, int64_t max, int16_t* dst) const;

    int64_t bytes() const { return bytes_.load(std::memory_order_relaxed); }

private:
    bool write_locked(int64_t start, const int16_t* pcm, int64_t frames);
    void update_blocks(int64_t a, int64_t b);  // writer lock held
    int64_t read_ready_impl(int64_t pos, int64_t max, int16_t* dst, bool gate) const;
    int64_t ready_run_impl(int64_t pos, int64_t max, bool gate) const;

    std::atomic<bool> inited_{false};
    int64_t capacity_ = 0;
    int64_t end_ = 0;  // writer lock
    size_t pages_n_ = 0;
    std::unique_ptr<std::atomic<Page*>[]> pages_;
    size_t blocks_n_ = 0;
    mutable std::mutex wmu_;
    IntervalSet written_;
    std::atomic<int64_t> bytes_{0};
};

}  // namespace xc
