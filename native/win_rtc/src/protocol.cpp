#include "protocol.h"

#include <algorithm>
#include <cstring>

namespace xrtc {

bool valid_utf8(const uint8_t* data, size_t len);

namespace {

bool valid_text(const std::string& s) {
    return s.find('\0') == std::string::npos && valid_utf8(s);
}

bool valid_text(const uint8_t* p, size_t n) {
    if (std::memchr(p, 0, n) != nullptr) return false;
    return valid_utf8(p, n);
}

class Writer {
public:
    void u8(uint8_t v) { buf_.push_back(v); }
    void u16(uint16_t v) {
        buf_.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
        buf_.push_back(static_cast<uint8_t>(v & 0xFF));
    }
    void u32(uint32_t v) {
        buf_.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
        buf_.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
        buf_.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
        buf_.push_back(static_cast<uint8_t>(v & 0xFF));
    }
    void i32(int32_t v) { u32(static_cast<uint32_t>(v)); }
    void u64(uint64_t v) {
        for (int shift = 56; shift >= 0; shift -= 8) {
            buf_.push_back(static_cast<uint8_t>((v >> shift) & 0xFF));
        }
    }
    void raw(const uint8_t* p, size_t n) {
        if (n) buf_.insert(buf_.end(), p, p + n);
    }
    void str(const std::string& s) {
        u32(static_cast<uint32_t>(s.size()));
        raw(reinterpret_cast<const uint8_t*>(s.data()), s.size());
    }
    const std::vector<uint8_t>& bytes() const { return buf_; }
    std::vector<uint8_t> take() { return std::move(buf_); }

private:
    std::vector<uint8_t> buf_;
};

class Reader {
public:
    Reader(const uint8_t* p, size_t n) : p_(p), n_(n) {}

    bool u8(uint8_t& out) {
        if (left() < 1) return false;
        out = p_[i_++];
        return true;
    }
    bool u16(uint16_t& out) {
        if (left() < 2) return false;
        out = static_cast<uint16_t>((static_cast<uint16_t>(p_[i_]) << 8) | p_[i_ + 1]);
        i_ += 2;
        return true;
    }
    bool u32(uint32_t& out) {
        if (left() < 4) return false;
        out = (static_cast<uint32_t>(p_[i_]) << 24) | (static_cast<uint32_t>(p_[i_ + 1]) << 16) |
              (static_cast<uint32_t>(p_[i_ + 2]) << 8) | static_cast<uint32_t>(p_[i_ + 3]);
        i_ += 4;
        return true;
    }
    bool i32(int32_t& out) {
        uint32_t v = 0;
        if (!u32(v)) return false;
        out = static_cast<int32_t>(v);
        return true;
    }
    bool u64(uint64_t& out) {
        if (left() < 8) return false;
        uint64_t v = 0;
        for (int k = 0; k < 8; ++k) v = (v << 8) | p_[i_ + static_cast<size_t>(k)];
        i_ += 8;
        out = v;
        return true;
    }
    bool bytes(size_t count, std::vector<uint8_t>& out) {
        if (count > left()) return false;
        out.assign(p_ + i_, p_ + i_ + count);
        i_ += count;
        return true;
    }
    bool str(size_t max_len, std::string& out) {
        uint32_t len = 0;
        if (!u32(len)) return false;
        if (len > max_len || len > left()) return false;
        out.assign(reinterpret_cast<const char*>(p_ + i_), len);
        i_ += len;
        return valid_text(out);
    }
    size_t left() const { return n_ - i_; }
    const uint8_t* cursor() const { return p_ + i_; }
    void advance(size_t k) { i_ += k; }
    bool at_end() const { return i_ == n_; }

private:
    const uint8_t* p_;
    size_t n_;
    size_t i_ = 0;
};

void set_error(std::string* error, const char* message) {
    if (error) *error = message;
}

void write_limits(Writer& w, const Limits& l) {
    w.u32(l.max_frame_bytes);
    w.u32(l.max_xa_frame_bytes);
    w.u32(l.max_xc_bytes);
    w.u32(l.max_sdp_bytes);
    w.u64(l.max_xa_buffered_bytes);
}

bool read_limits(Reader& r, Limits& l) {
    return r.u32(l.max_frame_bytes) && r.u32(l.max_xa_frame_bytes) && r.u32(l.max_xc_bytes) &&
           r.u32(l.max_sdp_bytes) && r.u64(l.max_xa_buffered_bytes);
}

bool write_features(Writer& w, const std::vector<std::string>& features) {
    if (features.size() > 16) return false;
    for (const auto& f : features) {
        if (f.empty() || f.size() > 32 || !valid_text(f)) return false;
    }
    w.u16(static_cast<uint16_t>(features.size()));
    for (const auto& f : features) w.str(f);
    return true;
}

bool read_features(Reader& r, std::vector<std::string>& features) {
    uint16_t count = 0;
    if (!r.u16(count) || count > 16) return false;
    features.clear();
    features.reserve(count);
    for (uint16_t i = 0; i < count; ++i) {
        std::string f;
        if (!r.str(32, f) || f.empty()) return false;
        features.push_back(std::move(f));
    }
    return true;
}

bool write_ice(Writer& w, const IceCandidate& c) {
    if (c.candidate.size() > kMaxCandidateBytes || !valid_text(c.candidate)) return false;
    if (c.has_mid && (c.mid.size() > kMaxMidBytes || !valid_text(c.mid))) return false;
    if (c.mline_index < 0 || c.mline_index > kMaxMlineIndex) return false;
    w.str(c.candidate);
    w.u8(c.has_mid ? 1 : 0);
    if (c.has_mid) w.str(c.mid);
    w.i32(c.mline_index);
    return true;
}

bool read_ice(Reader& r, IceCandidate& c) {
    if (!r.str(kMaxCandidateBytes, c.candidate)) return false;
    uint8_t has_mid = 0;
    if (!r.u8(has_mid) || has_mid > 1) return false;
    c.has_mid = has_mid == 1;
    c.mid.clear();
    if (c.has_mid && !r.str(kMaxMidBytes, c.mid)) return false;
    if (!r.i32(c.mline_index) || c.mline_index < 0 || c.mline_index > kMaxMlineIndex) return false;
    return true;
}

}  // namespace

bool valid_utf8(const uint8_t* data, size_t len) {
    if (!data && len) return false;
    size_t i = 0;
    while (i < len) {
        uint8_t c = data[i];
        if (c <= 0x7F) {
            ++i;
            continue;
        }
        size_t need = 0;
        uint32_t cp = 0;
        if ((c & 0xE0) == 0xC0) {
            need = 1;
            cp = c & 0x1F;
            if (cp < 2) return false;  // reject overlong C0/C1 lead bytes
        } else if ((c & 0xF0) == 0xE0) {
            need = 2;
            cp = c & 0x0F;
        } else if ((c & 0xF8) == 0xF0) {
            need = 3;
            cp = c & 0x07;
            if (cp > 4) return false;
        } else {
            return false;  // continuation byte or invalid lead
        }
        if (len - i <= need) return false;
        for (size_t k = 1; k <= need; ++k) {
            uint8_t b = data[i + k];
            if ((b & 0xC0) != 0x80) return false;
            cp = (cp << 6) | (b & 0x3F);
        }
        if (need == 2) {
            if (cp < 0x800) return false;
            if (cp >= 0xD800 && cp <= 0xDFFF) return false;
        } else if (need == 3) {
            if (cp < 0x10000 || cp > 0x10FFFF) return false;
        }
        i += need + 1;
    }
    return true;
}

bool limits_request_valid(const Limits& r, std::string* error) {
    if (r.max_frame_bytes == 0 || r.max_xa_frame_bytes == 0 || r.max_xc_bytes == 0 || r.max_sdp_bytes == 0 ||
        r.max_xa_buffered_bytes == 0) {
        set_error(error, "limits must be positive");
        return false;
    }
    if (r.max_frame_bytes < kMinLimits.max_frame_bytes ||
        r.max_xa_frame_bytes < kMinLimits.max_xa_frame_bytes || r.max_xc_bytes < kMinLimits.max_xc_bytes ||
        r.max_sdp_bytes < kMinLimits.max_sdp_bytes ||
        r.max_xa_buffered_bytes < kMinLimits.max_xa_buffered_bytes) {
        set_error(error, "limits below minimum");
        return false;
    }
    if (r.max_xa_frame_bytes > kMaxFrameBody || r.max_xc_bytes > kMaxFrameBody || r.max_sdp_bytes > kMaxFrameBody) {
        // A single frame can never carry more than the hard frame body cap; tighten instead of rejecting.
    }
    return true;
}

Limits tighten_limits(const Limits& r) {
    Limits t;
    t.max_frame_bytes = std::min(r.max_frame_bytes, kHardLimits.max_frame_bytes);
    t.max_xa_frame_bytes = std::min(r.max_xa_frame_bytes, kHardLimits.max_xa_frame_bytes);
    t.max_xc_bytes = std::min(r.max_xc_bytes, kHardLimits.max_xc_bytes);
    t.max_sdp_bytes = std::min(r.max_sdp_bytes, kHardLimits.max_sdp_bytes);
    t.max_xa_buffered_bytes = std::min(r.max_xa_buffered_bytes, kHardLimits.max_xa_buffered_bytes);
    return t;
}

bool encode_frame(const Frame& f, const Limits& limits, std::vector<uint8_t>& out, std::string* error) {
    if (limits.max_frame_bytes == 0 || limits.max_frame_bytes > kMaxFrameBody) {
        set_error(error, "invalid frame limit");
        return false;
    }
    Writer w;
    w.u8(static_cast<uint8_t>(f.type));
    switch (f.type) {
        case FrameType::Hello: {
            const auto& h = f.hello;
            if (h.major == 0 || (h.role != RtcRole::Offerer && h.role != RtcRole::Answerer)) {
                set_error(error, "invalid hello");
                return false;
            }
            if (h.app_build.size() > 64 || !valid_text(h.app_build) || h.platform.empty() ||
                h.platform.size() > 32 || !valid_text(h.platform) || h.arch.empty() || h.arch.size() > 32 ||
                !valid_text(h.arch) || h.runtime_abi.empty() || h.runtime_abi.size() > 64 ||
                !valid_text(h.runtime_abi) || h.nonce.empty() || h.nonce.size() > 64 || !valid_text(h.nonce)) {
                set_error(error, "invalid hello field");
                return false;
            }
            w.u8(h.major);
            w.u8(h.minor);
            w.u8(static_cast<uint8_t>(h.role));
            w.str(h.app_build);
            w.str(h.platform);
            w.str(h.arch);
            w.str(h.runtime_abi);
            if (!write_features(w, h.features)) {
                set_error(error, "invalid hello features");
                return false;
            }
            w.str(h.nonce);
            write_limits(w, h.limits);
            break;
        }
        case FrameType::Accepted: {
            const auto& a = f.accepted;
            if (a.major == 0 || a.nonce.empty() || a.nonce.size() > 64 || !valid_text(a.nonce)) {
                set_error(error, "invalid accepted");
                return false;
            }
            w.u8(a.major);
            w.u8(a.minor);
            w.str(a.nonce);
            if (!write_features(w, a.features)) {
                set_error(error, "invalid accepted features");
                return false;
            }
            write_limits(w, a.limits);
            break;
        }
        case FrameType::Rejected:
        case FrameType::Error: {
            if (f.message.size() > kMaxMessageBytes || !valid_text(f.message)) {
                set_error(error, "invalid error message");
                return false;
            }
            w.u16(f.code);
            w.str(f.message);
            break;
        }
        case FrameType::Offer:
        case FrameType::Close:
        case FrameType::Reset:
        case FrameType::LocalIceEnd:
            break;
        case FrameType::AcceptOffer:
        case FrameType::ApplyAnswer:
        case FrameType::SdpOffer:
        case FrameType::SdpAnswer: {
            if (f.sdp.empty() || f.sdp.size() > kMaxSdpBytes || f.sdp.size() > limits.max_sdp_bytes ||
                !valid_text(f.sdp)) {
                set_error(error, "invalid sdp");
                return false;
            }
            w.str(f.sdp);
            break;
        }
        case FrameType::AddRemoteIce:
        case FrameType::LocalIce:
            if (!write_ice(w, f.ice)) {
                set_error(error, "invalid ice candidate");
                return false;
            }
            break;
        case FrameType::State:
            if (static_cast<uint8_t>(f.state) > static_cast<uint8_t>(LinkState::Closed)) {
                set_error(error, "invalid state");
                return false;
            }
            w.u8(static_cast<uint8_t>(f.state));
            break;
        case FrameType::XaData: {
            if (f.bytes.empty() || f.bytes.size() > kMaxXaFrameBytes || f.bytes.size() > limits.max_xa_frame_bytes) {
                set_error(error, "invalid xa frame");
                return false;
            }
            w.raw(f.bytes.data(), f.bytes.size());
            break;
        }
        case FrameType::XcText: {
            if (f.text.size() > kMaxXcBytes || f.text.size() > limits.max_xc_bytes || !valid_text(f.text)) {
                set_error(error, "invalid xc text");
                return false;
            }
            w.raw(reinterpret_cast<const uint8_t*>(f.text.data()), f.text.size());
            break;
        }
        case FrameType::XaResult:
            if (f.buffered > kMaxBufferedReport) {
                set_error(error, "invalid buffered report");
                return false;
            }
            w.u8(f.flag ? 1 : 0);
            w.u64(f.buffered);
            break;
        case FrameType::XaBuffered:
            if (f.buffered > kMaxBufferedReport) {
                set_error(error, "invalid buffered report");
                return false;
            }
            w.u64(f.buffered);
            break;
        default:
            set_error(error, "unknown frame type");
            return false;
    }
    const auto& bytes = w.bytes();
    if (bytes.empty() || bytes.size() > kMaxFrameBody || bytes.size() > limits.max_frame_bytes) {
        set_error(error, "frame exceeds limit");
        return false;
    }
    out = w.take();
    return true;
}

bool decode_frame(const uint8_t* body, size_t len, const Limits& limits, Frame& out, std::string* error) {
    if (!body || len == 0 || len > kMaxFrameBody || len > limits.max_frame_bytes) {
        set_error(error, "invalid frame length");
        return false;
    }
    Reader r(body, len);
    uint8_t type_raw = 0;
    if (!r.u8(type_raw)) {
        set_error(error, "short frame");
        return false;
    }
    out = Frame{};
    out.type = static_cast<FrameType>(type_raw);
    bool ok = true;
    switch (out.type) {
        case FrameType::Hello: {
            auto& h = out.hello;
            uint8_t role = 0;
            ok = r.u8(h.major) && r.u8(h.minor) && r.u8(role) && role <= 1 &&
                 r.str(64, h.app_build) && r.str(32, h.platform) && !h.platform.empty() && r.str(32, h.arch) &&
                 !h.arch.empty() && r.str(64, h.runtime_abi) && !h.runtime_abi.empty() &&
                 read_features(r, h.features) && r.str(64, h.nonce) && !h.nonce.empty() && read_limits(r, h.limits);
            if (ok) h.role = static_cast<RtcRole>(role);
            break;
        }
        case FrameType::Accepted: {
            auto& a = out.accepted;
            ok = r.u8(a.major) && r.u8(a.minor) && r.str(64, a.nonce) && !a.nonce.empty() &&
                 read_features(r, a.features) && read_limits(r, a.limits);
            break;
        }
        case FrameType::Rejected:
        case FrameType::Error:
            ok = r.u16(out.code) && r.str(kMaxMessageBytes, out.message);
            break;
        case FrameType::Offer:
        case FrameType::Close:
        case FrameType::Reset:
        case FrameType::LocalIceEnd:
            break;
        case FrameType::AcceptOffer:
        case FrameType::ApplyAnswer:
        case FrameType::SdpOffer:
        case FrameType::SdpAnswer:
            ok = r.str(std::min<uint32_t>(limits.max_sdp_bytes, kMaxSdpBytes), out.sdp) && !out.sdp.empty();
            break;
        case FrameType::AddRemoteIce:
        case FrameType::LocalIce:
            ok = read_ice(r, out.ice);
            break;
        case FrameType::State: {
            uint8_t st = 0;
            ok = r.u8(st) && st <= static_cast<uint8_t>(LinkState::Closed);
            if (ok) out.state = static_cast<LinkState>(st);
            break;
        }
        case FrameType::XaData: {
            const uint32_t cap = std::min<uint32_t>(limits.max_xa_frame_bytes, kMaxXaFrameBytes);
            if (r.left() == 0 || r.left() > cap) {
                ok = false;
            } else {
                ok = r.bytes(r.left(), out.bytes);
            }
            break;
        }
        case FrameType::XcText: {
            const size_t cap = std::min<uint32_t>(limits.max_xc_bytes, kMaxXcBytes);
            if (!r.at_end() && r.left() > cap) {
                ok = false;
            } else if (r.left() > 0) {
                const uint8_t* p = r.cursor();
                const size_t n = r.left();
                if (!valid_text(p, n)) {
                    ok = false;
                } else {
                    out.text.assign(reinterpret_cast<const char*>(p), n);
                    r.advance(n);
                }
            }
            break;
        }
        case FrameType::XaResult: {
            uint8_t flag = 0;
            ok = r.u8(flag) && flag <= 1 && r.u64(out.buffered) && out.buffered <= kMaxBufferedReport;
            if (ok) out.flag = flag == 1;
            break;
        }
        case FrameType::XaBuffered:
            ok = r.u64(out.buffered) && out.buffered <= kMaxBufferedReport;
            break;
        default:
            ok = false;
            break;
    }
    if (!ok || !r.at_end()) {
        set_error(error, "malformed frame");
        out = Frame{};
        return false;
    }
    return true;
}

std::string reject_code_name(uint16_t code) {
    switch (static_cast<RejectCode>(code)) {
        case RejectCode::UnsupportedMajor: return "UNSUPPORTED_MAJOR";
        case RejectCode::InvalidHello: return "INVALID_HELLO";
        case RejectCode::RoleUnsupported: return "ROLE_UNSUPPORTED";
        case RejectCode::FeatureMissing: return "FEATURE_MISSING";
        case RejectCode::LimitInvalid: return "LIMIT_INVALID";
        case RejectCode::BackendUnavailable: return "BACKEND_UNAVAILABLE";
        case RejectCode::Malformed: return "MALFORMED";
        case RejectCode::ProtocolError: return "PROTOCOL_ERROR";
        case RejectCode::Backpressure: return "BACKPRESSURE";
        case RejectCode::SessionState: return "SESSION_STATE";
        case RejectCode::Closed: return "CLOSED";
        case RejectCode::RateLimited: return "RATE_LIMITED";
        case RejectCode::Internal: return "INTERNAL";
        default: return "UNKNOWN";
    }
}

}  // namespace xrtc
