#include "pcmstore.h"

#include <algorithm>
#include <chrono>
#include <climits>
#include <cstring>
#include <thread>

namespace xc {

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
namespace {
std::atomic<bool> g_retirer_collect_gate_armed{false};
std::atomic<bool> g_retirer_collect_gate_entered{false};
std::atomic<bool> g_retirer_collect_gate_release{true};
}  // namespace
void retirer_test_collect_gate_arm(bool on) {
    g_retirer_collect_gate_entered.store(false, std::memory_order_relaxed);
    g_retirer_collect_gate_release.store(!on, std::memory_order_release);
    g_retirer_collect_gate_armed.store(on, std::memory_order_release);
}
bool retirer_test_collect_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_retirer_collect_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void retirer_test_collect_gate_release() {
    g_retirer_collect_gate_release.store(true, std::memory_order_release);
}
bool retirer_test_collect_gate_entered() {
    return g_retirer_collect_gate_entered.load(std::memory_order_acquire);
}
void retirer_test_collect_gate_reach() {
    if (!g_retirer_collect_gate_armed.exchange(false, std::memory_order_acq_rel)) return;
    g_retirer_collect_gate_entered.store(true, std::memory_order_release);
    while (!g_retirer_collect_gate_release.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_retirer_collect_gate_entered.store(false, std::memory_order_release);
}
#endif

PcmStore::~PcmStore() {
    if (!pages_) return;
    for (size_t i = 0; i < pages_n_; ++i) delete[] pages_[i].load(std::memory_order_relaxed);
}

void PcmStore::init(int64_t capacity) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (inited_.load(std::memory_order_relaxed)) return;
    capacity_ = std::max<int64_t>(capacity, kBlock);
    end_ = capacity_;
    pages_n_ = static_cast<size_t>((capacity_ + kPage - 1) / kPage);
    pages_.reset(new std::atomic<int16_t*>[pages_n_]);
    for (size_t i = 0; i < pages_n_; ++i) pages_[i].store(nullptr, std::memory_order_relaxed);
    blocks_n_ = static_cast<size_t>((capacity_ + kBlock - 1) / kBlock);
    ready_.reset(new std::atomic<uint8_t>[blocks_n_]);
    for (size_t i = 0; i < blocks_n_; ++i) ready_[i].store(0, std::memory_order_relaxed);
    inited_.store(true, std::memory_order_release);
}

bool PcmStore::write(int64_t start, const int16_t* pcm, int64_t frames) {
    std::lock_guard<std::mutex> lk(wmu_);
    return write_locked(start, pcm, frames);
}

bool PcmStore::write_if(int64_t start, const int16_t* pcm, int64_t frames, bool (*validate)(void*), void* ctx) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (!inited_.load(std::memory_order_relaxed)) return false;
    if (validate && !validate(ctx)) return false;
    return write_locked(start, pcm, frames);
}

bool PcmStore::write_locked(int64_t start, const int16_t* pcm, int64_t frames) {
    if (!inited_.load(std::memory_order_relaxed) || !pcm || frames <= 0 || start < 0) return false;
    if (start > INT64_MAX - frames) return false;
    int64_t a = start;
    int64_t b = std::min<int64_t>(start + frames, capacity_);
    if (a >= b) return false;
    int64_t cur = a;
    while (cur < b) {
        auto g = written_.first_gap(cur, b);
        if (g.first >= b) break;
        const int64_t seg_a = g.first;
        const int64_t seg_b = std::min<int64_t>(g.second, b);
        int64_t p = seg_a;
        while (p < seg_b) {
            size_t idx = static_cast<size_t>(p / kPage);
            int64_t page_start = static_cast<int64_t>(idx) * kPage;
            int64_t n = std::min<int64_t>(seg_b - p, page_start + kPage - p);
            int16_t* page = pages_[idx].load(std::memory_order_relaxed);
            if (!page) {
                page = new int16_t[kPage * kChannels]();
                bytes_.fetch_add(kPage * kChannels * 2, std::memory_order_relaxed);
                pages_[idx].store(page, std::memory_order_release);
            }
            std::memcpy(page + (p - page_start) * kChannels, pcm + (p - start) * kChannels,
                        static_cast<size_t>(n) * kChannels * sizeof(int16_t));
            p += n;
        }
        written_.add(seg_a, seg_b);
        update_blocks(seg_a, seg_b);
        cur = seg_b;
    }
    return true;
}

void PcmStore::update_blocks(int64_t a, int64_t b) {
    if (a >= b) return;
    for (int64_t blk = a / kBlock; blk <= (b - 1) / kBlock && blk < static_cast<int64_t>(blocks_n_); ++blk) {
        int64_t bs = blk * kBlock;
        int64_t be = std::min<int64_t>(bs + kBlock, end_);
        if (be <= bs) continue;
        if (written_.contains(bs, be)) ready_[blk].store(1, std::memory_order_release);
    }
}

void PcmStore::set_end(int64_t end) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (!inited_.load(std::memory_order_relaxed)) return;
    end_ = std::clamp<int64_t>(end, 0, capacity_);
    if (end_ > 0) {
        int64_t blk = (end_ - 1) / kBlock;
        update_blocks(blk * kBlock, end_);
    }
}

static void evict_outside_impl(
    int64_t keep_from, int64_t keep_to, int64_t capacity, size_t pages_n, size_t blocks_n,
    std::atomic<int16_t*>* pages, std::atomic<uint8_t>* ready, IntervalSet* written,
    std::atomic<int64_t>* bytes, Retirer* r, const std::atomic<uint64_t>* gen_src, uint64_t fallback_gen) {
    for (size_t idx = 0; idx < pages_n; ++idx) {
        int16_t* page = pages[idx].load(std::memory_order_relaxed);
        if (!page) continue;
        int64_t pa = static_cast<int64_t>(idx) * PcmStore::kPage;
        int64_t pb = std::min<int64_t>(pa + PcmStore::kPage, capacity);
        if (!(pb <= keep_from || pa >= keep_to)) continue;
        for (int64_t blk = pa / PcmStore::kBlock; blk * PcmStore::kBlock < pb && blk < static_cast<int64_t>(blocks_n); ++blk)
            ready[blk].store(0, std::memory_order_release);
        written->remove(pa, pb);
        pages[idx].store(nullptr, std::memory_order_release);
        bytes->fetch_sub(PcmStore::kPage * PcmStore::kChannels * 2, std::memory_order_relaxed);
        const uint64_t retire_gen = gen_src ? gen_src->load(std::memory_order_acquire) : fallback_gen;
        r->retire([page] { delete[] page; }, retire_gen);
    }
}

void PcmStore::evict_outside(int64_t keep_from, int64_t keep_to, Retirer* r, uint64_t gen) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (!inited_.load(std::memory_order_relaxed)) return;
    evict_outside_impl(keep_from, keep_to, capacity_, pages_n_, blocks_n_, pages_.get(), ready_.get(), &written_,
                       &bytes_, r, nullptr, gen);
}

void PcmStore::evict_outside(int64_t keep_from, int64_t keep_to, Retirer* r, const std::atomic<uint64_t>* gen_src) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (!inited_.load(std::memory_order_relaxed)) return;
    evict_outside_impl(keep_from, keep_to, capacity_, pages_n_, blocks_n_, pages_.get(), ready_.get(), &written_,
                       &bytes_, r, gen_src, 0);
}

bool PcmStore::evict_outside_if(int64_t keep_from, int64_t keep_to, Retirer* r,
                                const std::atomic<uint64_t>* gen_src, bool (*validate)(void*), void* ctx) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (!inited_.load(std::memory_order_relaxed)) return true;
    if (validate && !validate(ctx)) return false;
    evict_outside_impl(keep_from, keep_to, capacity_, pages_n_, blocks_n_, pages_.get(), ready_.get(), &written_,
                       &bytes_, r, gen_src, 0);
    return true;
}

void PcmStore::clear(Retirer* r, uint64_t gen) { evict_outside(LLONG_MAX, LLONG_MAX, r, gen); }

void PcmStore::clear(Retirer* r, const std::atomic<uint64_t>* gen_src) { evict_outside(LLONG_MAX, LLONG_MAX, r, gen_src); }

int64_t PcmStore::first_missing(int64_t from, int64_t to) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (!inited_.load(std::memory_order_relaxed)) return from;
    int64_t t = std::min(to, end_);
    if (from >= t) return to;
    auto g = written_.first_gap(std::max<int64_t>(0, from), t);
    return g.first >= t ? to : g.first;
}

bool PcmStore::read_if_ready(int64_t pos, int64_t frames, int16_t* dst) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (!inited_.load(std::memory_order_relaxed) || !dst || frames <= 0) return false;
    int64_t req_end = pos + frames;
    int64_t a = std::max<int64_t>(0, pos);
    int64_t b = std::min<int64_t>(req_end, end_);
    if (b > a) {
        auto g = written_.first_gap(a, b);
        if (g.first < b) return false;
    }
    std::memset(dst, 0, static_cast<size_t>(frames) * kChannels * sizeof(int16_t));
    if (b > a) {
        read(a, b - a, dst + (a - pos) * kChannels);
    }
    return true;
}

int64_t PcmStore::ready_run(int64_t pos, int64_t max) const {
    if (pos < 0 || max <= 0 || !inited_.load(std::memory_order_acquire)) return 0;
    int64_t n = 0;
    while (n < max) {
        int64_t blk = (pos + n) / kBlock;
        if (blk >= static_cast<int64_t>(blocks_n_)) break;
        if (!ready_[blk].load(std::memory_order_acquire)) break;
        n = std::min<int64_t>(max, (blk + 1) * kBlock - pos);
    }
    return n;
}

void PcmStore::read(int64_t pos, int64_t frames, int16_t* dst) const {
    int64_t p = pos;
    int64_t end = pos + frames;
    while (p < end) {
        size_t idx = static_cast<size_t>(p / kPage);
        int64_t page_start = static_cast<int64_t>(idx) * kPage;
        int64_t n = std::min<int64_t>(end - p, page_start + kPage - p);
        const int16_t* page = idx < pages_n_ ? pages_[idx].load(std::memory_order_acquire) : nullptr;
        if (page) {
            std::memcpy(dst + (p - pos) * kChannels, page + (p - page_start) * kChannels,
                        static_cast<size_t>(n) * kChannels * sizeof(int16_t));
        } else {
            std::memset(dst + (p - pos) * kChannels, 0, static_cast<size_t>(n) * kChannels * sizeof(int16_t));
        }
        p += n;
    }
}

}  // namespace xc
