#include "ice_policy.h"

#include <array>
#include <cctype>
#include <cstdint>
#include <cstdlib>

namespace xrtc {
namespace {

struct Addr {
    enum class Kind { V4, V6 } kind = Kind::V4;
    uint32_t v4 = 0;
    std::array<uint16_t, 8> v6{};

    bool is_lan_host() const {
        if (kind == Kind::V4) {
            const uint32_t b0 = (v4 >> 24) & 0xFF;
            const uint32_t b1 = (v4 >> 16) & 0xFF;
            if (b0 == 0 || b0 == 127 || b0 >= 224) return false;
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return false;  // CGNAT / Tailscale
            if (b0 == 10) return true;
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
            if (b0 == 192 && b1 == 168) return true;
            if (b0 == 169 && b1 == 254) return true;
            return false;
        }
        const auto& g = v6;
        bool all_zero = true;
        for (uint16_t x : g) {
            if (x != 0) {
                all_zero = false;
                break;
            }
        }
        if (all_zero) return false;
        if (g[0] == 0 && g[1] == 0 && g[2] == 0 && g[3] == 0 && g[4] == 0 && g[5] == 0 && g[6] == 0 &&
            g[7] == 1) {
            return false;  // ::1
        }
        if ((g[0] & 0xFF00) == 0xFF00) return false;  // multicast
        if (is_link_local()) return true;
        if ((g[0] & 0xFE00) == 0xFC00) return true;  // ULA fc00::/7
        return false;
    }

    bool is_link_local() const {
        return kind == Kind::V6 && (v6[0] & 0xFFC0) == 0xFE80;
    }

    bool prefix64_matches(const Addr& other) const {
        return kind == Kind::V6 && other.kind == Kind::V6 && v6[0] == other.v6[0] && v6[1] == other.v6[1] &&
               v6[2] == other.v6[2] && v6[3] == other.v6[3];
    }
};

bool parse_v4(const std::string& raw, uint32_t& out) {
    uint32_t acc = 0;
    int segs = 0;
    size_t start = 0;
    for (size_t i = 0; i <= raw.size(); ++i) {
        if (i == raw.size() || raw[i] == '.') {
            if (i == start) return false;
            int value = 0;
            for (size_t k = start; k < i; ++k) {
                const unsigned char c = static_cast<unsigned char>(raw[k]);
                if (c < '0' || c > '9') return false;
                value = value * 10 + (c - '0');
                if (value > 255) return false;
            }
            acc = (acc << 8) | static_cast<uint32_t>(value);
            ++segs;
            if (segs > 4) return false;
            start = i + 1;
        }
    }
    if (segs != 4) return false;
    out = acc;
    return true;
}

bool parse_side(const std::string& side, std::vector<uint16_t>& out) {
    if (side.empty()) return true;
    size_t start = 0;
    bool last_was_v4 = false;
    for (size_t i = 0; i <= side.size(); ++i) {
        if (i != side.size() && side[i] != ':') continue;
        const std::string part = side.substr(start, i - start);
        if (part.empty()) return false;
        if (part.find('.') != std::string::npos) {
            if (i != side.size()) return false;
            uint32_t v4 = 0;
            if (!parse_v4(part, v4)) return false;
            out.push_back(static_cast<uint16_t>((v4 >> 16) & 0xFFFF));
            out.push_back(static_cast<uint16_t>(v4 & 0xFFFF));
            last_was_v4 = true;
        } else {
            if (last_was_v4 || part.size() > 4) return false;
            uint16_t value = 0;
            for (char ch : part) {
                const unsigned char c = static_cast<unsigned char>(ch);
                int digit = -1;
                if (c >= '0' && c <= '9') digit = c - '0';
                else if (c >= 'a' && c <= 'f') digit = c - 'a' + 10;
                else if (c >= 'A' && c <= 'F') digit = c - 'A' + 10;
                if (digit < 0) return false;
                value = static_cast<uint16_t>((value << 4) | digit);
            }
            out.push_back(value);
        }
        start = i + 1;
    }
    return true;
}

bool parse_v6(const std::string& raw, std::array<uint16_t, 8>& out) {
    const size_t dbl = raw.find("::");
    if (dbl != std::string::npos && raw.find("::", dbl + 2) != std::string::npos) return false;
    const std::string left_str = dbl == std::string::npos ? raw : raw.substr(0, dbl);
    std::vector<uint16_t> left;
    if (!parse_side(left_str, left)) return false;
    if (dbl == std::string::npos) {
        if (left.size() != 8) return false;
        for (size_t i = 0; i < 8; ++i) out[i] = left[i];
        return true;
    }
    std::vector<uint16_t> right;
    if (!parse_side(raw.substr(dbl + 2), right)) return false;
    if (left.size() + right.size() >= 8) return false;
    const size_t zeros = 8 - left.size() - right.size();
    if (zeros < 1) return false;
    out.fill(0);
    for (size_t i = 0; i < left.size(); ++i) out[i] = left[i];
    for (size_t i = 0; i < right.size(); ++i) out[left.size() + zeros + i] = right[i];
    return true;
}

bool parse_addr(const std::string& raw, Addr& out) {
    if (raw.find('.') != std::string::npos && raw.find(':') == std::string::npos) {
        uint32_t v4 = 0;
        if (!parse_v4(raw, v4)) return false;
        out.kind = Addr::Kind::V4;
        out.v4 = v4;
        return true;
    }
    if (raw.find(':') == std::string::npos) return false;
    std::array<uint16_t, 8> g{};
    if (!parse_v6(raw, g)) return false;
    if (g[0] == 0 && g[1] == 0 && g[2] == 0 && g[3] == 0 && g[4] == 0 && g[5] == 0xFFFF) {
        out.kind = Addr::Kind::V4;
        out.v4 = (static_cast<uint32_t>(g[6]) << 16) | static_cast<uint32_t>(g[7]);
        return true;
    }
    out.kind = Addr::Kind::V6;
    out.v6 = g;
    return true;
}

bool ascii_ieq(const std::string& a, const char* lower_b) {
    const size_t n = std::char_traits<char>::length(lower_b);
    if (a.size() != n) return false;
    for (size_t i = 0; i < n; ++i) {
        unsigned char c = static_cast<unsigned char>(a[i]);
        if (c >= 'A' && c <= 'Z') c = static_cast<unsigned char>(c - 'A' + 'a');
        if (c != static_cast<unsigned char>(lower_b[i])) return false;
    }
    return true;
}

bool ends_with_local(const std::string& host) {
    const std::string suffix = ".local";
    if (host.size() < suffix.size()) return false;
    const size_t off = host.size() - suffix.size();
    for (size_t i = 0; i < suffix.size(); ++i) {
        unsigned char c = static_cast<unsigned char>(host[off + i]);
        if (c >= 'A' && c <= 'Z') c = static_cast<unsigned char>(c - 'A' + 'a');
        if (c != static_cast<unsigned char>(suffix[i])) return false;
    }
    return true;
}

bool is_space(unsigned char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\v' || c == '\f';
}

std::vector<std::string> split_ws_trimmed(const std::string& text) {
    size_t start = 0;
    size_t end = text.size();
    while (start < end && is_space(static_cast<unsigned char>(text[start]))) ++start;
    while (end > start && is_space(static_cast<unsigned char>(text[end - 1]))) --end;
    std::vector<std::string> out;
    size_t i = start;
    while (i < end) {
        while (i < end && is_space(static_cast<unsigned char>(text[i]))) ++i;
        if (i >= end) break;
        const size_t token_start = i;
        while (i < end && !is_space(static_cast<unsigned char>(text[i]))) ++i;
        out.emplace_back(text.substr(token_start, i - token_start));
    }
    return out;
}

std::vector<std::string> split_lines(const std::string& text) {
    std::vector<std::string> out;
    if (text.empty()) return out;
    size_t start = 0;
    size_t i = 0;
    while (i < text.size()) {
        const unsigned char c = static_cast<unsigned char>(text[i]);
        const bool brk = c == '\n' || c == '\r' || c == '\v' || c == '\f' || (c >= 0x1C && c <= 0x1E);
        if (brk) {
            out.emplace_back(text.substr(start, i - start));
            if (c == '\r' && i + 1 < text.size() && text[i + 1] == '\n') ++i;
            start = i + 1;
        }
        ++i;
    }
    if (start < text.size()) out.emplace_back(text.substr(start));
    return out;
}

std::string strip_zone(const std::string& raw) {
    const size_t pct = raw.find('%');
    return pct == std::string::npos ? raw : raw.substr(0, pct);
}

}  // namespace

bool is_host_candidate(const std::string& candidate, const std::vector<std::string>* local_addrs) {
    if (candidate.empty()) return true;
    const auto parts = split_ws_trimmed(candidate);
    size_t typ_idx = parts.size();
    for (size_t i = 0; i < parts.size(); ++i) {
        if (parts[i] == "typ") {
            typ_idx = i;
            break;
        }
    }
    if (typ_idx == parts.size() || typ_idx + 1 >= parts.size()) return false;
    if (!ascii_ieq(parts[typ_idx + 1], "host")) return false;
    if (parts.size() <= 4) return false;
    const std::string host = strip_zone(parts[4]);
    Addr parsed;
    if (!parse_addr(host, parsed)) return ends_with_local(host);
    if (!parsed.is_lan_host()) return false;
    if (local_addrs) {
        if (parsed.kind == Addr::Kind::V4) {
            const uint32_t target24 = parsed.v4 & 0xFFFFFF00u;
            for (const auto& raw : *local_addrs) {
                Addr loc;
                if (!parse_addr(strip_zone(raw), loc)) continue;
                if (loc.kind != Addr::Kind::V4) continue;
                if ((loc.v4 & 0xFFFFFF00u) == target24) return true;
            }
            return false;
        }
        if (!parsed.is_link_local()) {
            std::vector<Addr> local_ulas;
            for (const auto& raw : *local_addrs) {
                Addr loc;
                if (!parse_addr(strip_zone(raw), loc)) continue;
                if (loc.kind != Addr::Kind::V6) continue;
                if (!loc.is_link_local() && loc.is_lan_host()) local_ulas.push_back(loc);
            }
            if (!local_ulas.empty()) {
                for (const auto& loc : local_ulas) {
                    if (loc.prefix64_matches(parsed)) return true;
                }
                return false;
            }
        }
    }
    return true;
}

std::string lan_only_sdp(const std::string& sdp, const std::vector<std::string>* local_addrs) {
    std::string out;
    const auto lines = split_lines(sdp);
    for (const auto& line : lines) {
        if (line.rfind("a=candidate:", 0) == 0 && !is_host_candidate(line.substr(2), local_addrs)) continue;
        out += line;
        out += "\r\n";
    }
    if (lines.empty()) out = "\r\n";
    return out;
}

}  // namespace xrtc
