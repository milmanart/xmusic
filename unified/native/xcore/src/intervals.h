// Sorted set of disjoint half-open intervals [a, b). Not thread-safe; callers lock.
#pragma once

#include <algorithm>
#include <cstdint>
#include <utility>
#include <vector>

namespace xc {

class IntervalSet {
public:
    using Range = std::pair<int64_t, int64_t>;

    void add(int64_t a, int64_t b) {
        if (a >= b) return;
        // First interval whose end >= a (touching intervals merge).
        auto it = std::lower_bound(r_.begin(), r_.end(), a, [](const Range& x, int64_t v) { return x.second < v; });
        auto first = it;
        while (it != r_.end() && it->first <= b) {
            a = std::min(a, it->first);
            b = std::max(b, it->second);
            ++it;
        }
        it = r_.erase(first, it);
        r_.insert(it, {a, b});
    }

    void remove(int64_t a, int64_t b) {
        if (a >= b) return;
        std::vector<Range> out;
        out.reserve(r_.size() + 1);
        for (const auto& x : r_) {
            if (x.second <= a || x.first >= b) {
                out.push_back(x);
                continue;
            }
            if (x.first < a) out.push_back({x.first, a});
            if (x.second > b) out.push_back({b, x.second});
        }
        r_.swap(out);
    }

    bool contains(int64_t a, int64_t b) const {
        if (a >= b) return true;
        auto it = std::upper_bound(r_.begin(), r_.end(), a, [](int64_t v, const Range& x) { return v < x.first; });
        if (it == r_.begin()) return false;
        --it;
        return it->first <= a && it->second >= b;
    }

    // End of the covered run that contains `a` (== a if `a` is not covered).
    int64_t run_end(int64_t a) const {
        auto it = std::upper_bound(r_.begin(), r_.end(), a, [](int64_t v, const Range& x) { return v < x.first; });
        if (it == r_.begin()) return a;
        --it;
        return (it->first <= a && it->second > a) ? it->second : a;
    }

    // First uncovered gap inside [from, to): returns {gap_start, gap_end}; gap_start == to if fully covered.
    Range first_gap(int64_t from, int64_t to) const {
        int64_t p = from;
        while (p < to) {
            int64_t e = run_end(p);
            if (e == p) {
                // p is uncovered: the gap runs to the next interval start (or `to`).
                auto it = std::upper_bound(r_.begin(), r_.end(), p, [](int64_t v, const Range& x) { return v < x.first; });
                int64_t g_end = (it == r_.end()) ? to : std::min(to, it->first);
                return {p, g_end};
            }
            p = e;
        }
        return {to, to};
    }

    int64_t total() const {
        int64_t s = 0;
        for (const auto& x : r_) s += x.second - x.first;
        return s;
    }

    const std::vector<Range>& ranges() const { return r_; }
    void clear() { r_.clear(); }

private:
    std::vector<Range> r_;
};

}  // namespace xc
