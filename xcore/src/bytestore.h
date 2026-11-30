// Sparse in-RAM copy of a stream file: fixed pages allocated on first write plus a map of present bytes.
#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <vector>

#include "intervals.h"

namespace xc {

class ByteStore {
public:
    static constexpr int64_t kPage = 256 * 1024;

    explicit ByteStore(int64_t length);

    int64_t length() const { return length_; }

    // Copies `len` bytes at `offset` (clamped to the file length).
    void write(int64_t offset, const uint8_t* data, size_t len);
    // Copies [offset, offset+len) into dst if every byte is present; returns false otherwise.
    bool read(int64_t offset, uint8_t* dst, size_t len) const;
    bool has(int64_t a, int64_t b) const;
    // First missing gap in [from, to).
    IntervalSet::Range first_gap(int64_t from, int64_t to) const;
    int64_t resident() const;
    // Drops whole pages outside [keep_from, keep_to) (long tracks only).
    void evict_outside(int64_t keep_from, int64_t keep_to);
    // Marks [a, b) as missing (pages stay allocated); used by tests to simulate eviction.
    void forget(int64_t a, int64_t b);

private:
    const int64_t length_;
    mutable std::mutex mu_;
    std::vector<std::unique_ptr<uint8_t[]>> pages_;
    IntervalSet present_;
    int64_t resident_ = 0;
};

}  // namespace xc
