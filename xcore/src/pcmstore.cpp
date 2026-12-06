#include "pcmstore.h"

#include <algorithm>
#include <climits>
#include <cstring>

namespace xc {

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

void PcmStore::write(int64_t start, const int16_t* pcm, int64_t frames) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (!inited_.load(std::memory_order_relaxed)) return;
    int64_t a = std::max<int64_t>(start, 0);
    int64_t b = std::min<int64_t>(start + frames, capacity_);
    if (a >= b) return;
    int64_t p = a;
    while (p < b) {
        size_t idx = static_cast<size_t>(p / kPage);
        int64_t page_start = static_cast<int64_t>(idx) * kPage;
        int64_t n = std::min<int64_t>(b - p, page_start + kPage - p);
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
    written_.add(a, b);
    update_blocks(a, b);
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

void PcmStore::evict_outside(int64_t keep_from, int64_t keep_to, Retirer* r, uint64_t gen) {
    std::lock_guard<std::mutex> lk(wmu_);
    if (!inited_.load(std::memory_order_relaxed)) return;
    for (size_t idx = 0; idx < pages_n_; ++idx) {
        int16_t* page = pages_[idx].load(std::memory_order_relaxed);
        if (!page) continue;
        int64_t pa = static_cast<int64_t>(idx) * kPage;
        int64_t pb = std::min<int64_t>(pa + kPage, capacity_);
        if (!(pb <= keep_from || pa >= keep_to)) continue;
        for (int64_t blk = pa / kBlock; blk * kBlock < pb && blk < static_cast<int64_t>(blocks_n_); ++blk)
            ready_[blk].store(0, std::memory_order_release);
        written_.remove(pa, pb);
        pages_[idx].store(nullptr, std::memory_order_release);
        bytes_.fetch_sub(kPage * kChannels * 2, std::memory_order_relaxed);
        r->retire([page] { delete[] page; }, gen);
    }
}

void PcmStore::clear(Retirer* r, uint64_t gen) { evict_outside(LLONG_MAX, LLONG_MAX, r, gen); }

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
