// Bounded, pointer-free wire protocol between the desktop RtcLink proxy (Kotlin) and the RTC worker.
//
// Stream framing: u32be body length (1..kMaxFrameBody), then the body. The body starts with a u8 frame type;
// all integers are big-endian and strings are u32be byte length + UTF-8 bytes. Every frame is validated strictly:
// no trailing bytes, no unknown types, bounded strings, bounded frames, no raw pointers and no credentials.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace xrtc {

constexpr uint32_t kProtocolMajor = 1;
constexpr uint32_t kProtocolMinor = 1;

constexpr uint32_t kMaxFrameBody = 64 * 1024;
constexpr uint32_t kMaxXaFrameBytes = 24 + 32 * 1024;  // XaFrame header + MAX_PAYLOAD (32792)
constexpr uint32_t kMaxXcBytes = 8 * 1024;
constexpr uint32_t kMaxSdpBytes = 32 * 1024;
constexpr uint32_t kMaxCandidateBytes = 2048;
constexpr uint32_t kMaxMidBytes = 128;
constexpr uint32_t kMaxMessageBytes = 256;
constexpr uint64_t kMaxXaBufferedBytes = 1024ULL * 1024ULL;
constexpr uint64_t kMaxBufferedReport = 1ULL << 40;
constexpr int32_t kMaxMlineIndex = 1024;

struct Limits {
    uint32_t max_frame_bytes = kMaxFrameBody;
    uint32_t max_xa_frame_bytes = kMaxXaFrameBytes;
    uint32_t max_xc_bytes = kMaxXcBytes;
    uint32_t max_sdp_bytes = kMaxSdpBytes;
    uint64_t max_xa_buffered_bytes = kMaxXaBufferedBytes;
};

constexpr Limits kHardLimits{
    /*max_frame_bytes=*/kMaxFrameBody,
    /*max_xa_frame_bytes=*/kMaxXaFrameBytes,
    /*max_xc_bytes=*/kMaxXcBytes,
    /*max_sdp_bytes=*/kMaxSdpBytes,
    /*max_xa_buffered_bytes=*/kMaxXaBufferedBytes,
};

constexpr Limits kMinLimits{
    /*max_frame_bytes=*/1024,
    /*max_xa_frame_bytes=*/1024,
    /*max_xc_bytes=*/256,
    /*max_sdp_bytes=*/512,
    /*max_xa_buffered_bytes=*/64 * 1024,
};

enum class RtcRole : uint8_t {
    Offerer = 0,
    Answerer = 1,
};

enum class LinkState : uint8_t {
    New = 0,
    Connecting = 1,
    Open = 2,
    Failed = 3,
    Closed = 4,
};

enum class FrameType : uint8_t {
    Malformed = 0x00,
    Hello = 0x01,
    Accepted = 0x02,
    Rejected = 0x03,
    Error = 0x04,

    Offer = 0x10,
    AcceptOffer = 0x11,
    ApplyAnswer = 0x12,
    AddRemoteIce = 0x13,
    Close = 0x14,
    Reset = 0x15,

    SdpOffer = 0x20,
    SdpAnswer = 0x21,
    LocalIce = 0x22,
    LocalIceEnd = 0x23,
    State = 0x24,

    XaData = 0x30,
    XcText = 0x31,
    XaResult = 0x32,
    XaBuffered = 0x33,
};

// Typed error/rejection codes. Messages are short fixed strings and never echo raw SDP, candidates or audio.
enum class RejectCode : uint16_t {
    UnsupportedMajor = 1,
    InvalidHello = 2,
    RoleUnsupported = 3,
    FeatureMissing = 4,
    LimitInvalid = 5,
    BackendUnavailable = 6,
    Malformed = 7,
    ProtocolError = 8,
    Backpressure = 9,
    SessionState = 10,
    Closed = 11,
    RateLimited = 12,
    Internal = 13,
};

struct IceCandidate {
    std::string candidate;
    bool has_mid = false;
    std::string mid;
    int32_t mline_index = 0;
};

struct Hello {
    uint8_t major = kProtocolMajor;
    uint8_t minor = kProtocolMinor;
    RtcRole role = RtcRole::Offerer;
    std::string app_build;
    std::string platform;
    std::string arch;
    std::string runtime_abi;
    std::vector<std::string> features;
    std::string nonce;
    Limits limits;
};

struct Accepted {
    uint8_t major = kProtocolMajor;
    uint8_t minor = kProtocolMinor;
    std::string nonce;
    std::vector<std::string> features;
    Limits limits;
};

// A decoded/encoded frame. Only the fields belonging to `type` are meaningful.
struct Frame {
    FrameType type = FrameType::Malformed;
    Hello hello;
    Accepted accepted;
    uint16_t code = 0;
    std::string message;
    std::string sdp;
    IceCandidate ice;
    LinkState state = LinkState::New;
    std::vector<uint8_t> bytes;
    std::string text;
    bool flag = false;
    uint64_t buffered = 0;
};

// Strict UTF-8 validation (no overlong forms, no surrogates, no truncated sequences).
bool valid_utf8(const uint8_t* data, size_t len);
inline bool valid_utf8(const std::string& s) {
    return valid_utf8(reinterpret_cast<const uint8_t*>(s.data()), s.size());
}

// Requested limits must be non-zero and at least kMinLimits; values above kHardLimits are tightened by the worker.
bool limits_request_valid(const Limits& requested, std::string* error = nullptr);
// Element-wise min(requested, kHardLimits). Caller must validate the request first.
Limits tighten_limits(const Limits& requested);

bool encode_frame(const Frame& frame, const Limits& limits, std::vector<uint8_t>& out, std::string* error = nullptr);
// `limits` are the negotiated limits (before Hello, pass kHardLimits). The stream layer enforces
// max_frame_bytes separately before reading a body.
bool decode_frame(const uint8_t* body, size_t len, const Limits& limits, Frame& out, std::string* error = nullptr);

std::string reject_code_name(uint16_t code);

}  // namespace xrtc
