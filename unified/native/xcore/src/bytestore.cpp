#include "bytestore.h"

#include <algorithm>
#include <cstring>

namespace xc {

ByteStore::ByteStore(int64_t length) : length_(length < 0 ? 0 : length) {
    pages_.resize(static_cast<size_t>((length_ + kPage - 1) / kPage));
}

void ByteStore::write(int64_t offset, const uint8_t* data, size_t len) {
    if (offset < 0 || offset >= length_ || len == 0) return;
    int64_t end = std::min<int64_t>(length_, offset + static_cast<int64_t>(len));
    std::lock_guard<std::mutex> lk(mu_);
    int64_t p = offset;
    while (p < end) {
        size_t idx = static_cast<size_t>(p / kPage);
        int64_t page_start = static_cast<int64_t>(idx) * kPage;
        int64_t page_len = std::min<int64_t>(kPage, length_ - page_start);
        int64_t n = std::min<int64_t>(end - p, page_start + page_len - p);
        if (!pages_[idx]) {
            pages_[idx].reset(new uint8_t[static_cast<size_t>(page_len)]);
            resident_ += page_len;
        }
        std::memcpy(pages_[idx].get() + (p - page_start), data + (p - offset), static_cast<size_t>(n));
        p += n;
    }
    present_.add(offset, end);
}

bool ByteStore::read(int64_t offset, uint8_t* dst, size_t len) const {
    if (len == 0) return true;
    int64_t end = offset + static_cast<int64_t>(len);
    if (offset < 0 || end > length_) return false;
    std::lock_guard<std::mutex> lk(mu_);
    if (!present_.contains(offset, end)) return false;
    int64_t p = offset;
    while (p < end) {
        size_t idx = static_cast<size_t>(p / kPage);
        int64_t page_start = static_cast<int64_t>(idx) * kPage;
        int64_t n = std::min<int64_t>(end - p, page_start + kPage - p);
        std::memcpy(dst + (p - offset), pages_[idx].get() + (p - page_start), static_cast<size_t>(n));
        p += n;
    }
    return true;
}

bool ByteStore::has(int64_t a, int64_t b) const {
    std::lock_guard<std::mutex> lk(mu_);
    return present_.contains(a, std::min(b, length_));
}

IntervalSet::Range ByteStore::first_gap(int64_t from, int64_t to) const {
    std::lock_guard<std::mutex> lk(mu_);
    return present_.first_gap(std::max<int64_t>(0, from), std::min(to, length_));
}

int64_t ByteStore::resident() const {
    std::lock_guard<std::mutex> lk(mu_);
    return resident_;
}

void ByteStore::forget(int64_t a, int64_t b) {
    std::lock_guard<std::mutex> lk(mu_);
    present_.remove(a, b);
}

void ByteStore::evict_outside(int64_t keep_from, int64_t keep_to) {
    std::lock_guard<std::mutex> lk(mu_);
    for (size_t i = 1; i < pages_.size(); ++i) {  // page 0 holds the header (offload SRC_INIT)
        if (!pages_[i]) continue;
        int64_t a = static_cast<int64_t>(i) * kPage;
        int64_t b = std::min<int64_t>(length_, a + kPage);
        if (b <= keep_from || a >= keep_to) {
            pages_[i].reset();
            resident_ -= (b - a);
            present_.remove(a, b);
        }
    }
}

}  // namespace xc
