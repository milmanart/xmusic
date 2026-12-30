// Portable tests for the RTC worker: bounded protocol, LAN-only ICE policy, offerer/answerer flows, data channels,
// 1 MiB backpressure, malformed traffic, reset/reconnect, close/cancellation and pipe-EOF termination.
// Run with FakeBackend only: no sockets, no libdatachannel dependency.
#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <exception>
#include <iostream>
#include <memory>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

#include "fake_backend.h"
#include "ice_policy.h"
#include "protocol.h"
#include "rtc_backend.h"
#include "worker_core.h"
#include "worker_main.h"

using namespace xrtc;

namespace {

int g_failures = 0;
int g_checks = 0;

struct TestFailure : std::exception {};

#define REQUIRE(cond)                                                                                   \
    do {                                                                                                \
        ++g_checks;                                                                                     \
        if (!(cond)) {                                                                                  \
            std::cerr << "FAIL " << __FILE__ << ":" << __LINE__ << ": " #cond << std::endl;             \
            throw TestFailure{};                                                                        \
        }                                                                                               \
    } while (0)

std::string to_hex(const std::vector<uint8_t>& bytes) {
    static const char* kHex = "0123456789abcdef";
    std::string s;
    s.reserve(bytes.size() * 2);
    for (uint8_t b : bytes) {
        s.push_back(kHex[b >> 4]);
        s.push_back(kHex[b & 0x0F]);
    }
    return s;
}

Frame make_hello(RtcRole role = RtcRole::Offerer, uint8_t minor = 1, Limits limits = kHardLimits) {
    Frame f;
    f.type = FrameType::Hello;
    f.hello.major = kProtocolMajor;
    f.hello.minor = minor;
    f.hello.role = role;
    f.hello.app_build = "xmusic-test";
    f.hello.platform = "windows";
    f.hello.arch = "x64";
    f.hello.runtime_abi = "rtc-1";
    f.hello.features = {"rtc", "xa-binary", "xc-text", "lan-ice"};
    f.hello.nonce = "0123456789abcdef0123456789abcdef";
    f.hello.limits = limits;
    return f;
}

Frame make_simple(FrameType type) {
    Frame f;
    f.type = type;
    return f;
}

Frame make_sdp(FrameType type, const std::string& sdp) {
    Frame f;
    f.type = type;
    f.sdp = sdp;
    return f;
}

Frame make_ice(FrameType type, const std::string& candidate, bool has_mid = true, const std::string& mid = "0",
               int32_t mline = 0) {
    Frame f;
    f.type = type;
    f.ice.candidate = candidate;
    f.ice.has_mid = has_mid;
    f.ice.mid = mid;
    f.ice.mline_index = mline;
    return f;
}

Frame make_xa(std::vector<uint8_t> bytes) {
    Frame f;
    f.type = FrameType::XaData;
    f.bytes = std::move(bytes);
    return f;
}

Frame make_xc(const std::string& text) {
    Frame f;
    f.type = FrameType::XcText;
    f.text = text;
    return f;
}

std::vector<uint8_t> encode_input(Frame f, const Limits& limits = kHardLimits) {
    std::vector<uint8_t> body;
    std::string err;
    bool ok = encode_frame(f, limits, body, &err);
    REQUIRE(ok);
    return body;
}

bool decode_output(const std::vector<uint8_t>& body, Frame& out) {
    std::string err;
    return decode_frame(body.data(), body.size(), kHardLimits, out, &err);
}

struct Harness {
    FakeBackend* fake = nullptr;
    std::unique_ptr<WorkerCore> core;
    std::vector<Frame> out;
    std::vector<std::string> logs;
    bool send_result = true;

    Harness() {
        auto backend = std::make_unique<FakeBackend>();
        fake = backend.get();
        SendFrameFn send = [this](const std::vector<uint8_t>& body) -> bool {
            if (!send_result) return false;
            Frame decoded;
            if (!decode_output(body, decoded)) {
                logs.push_back("TEST_OUTPUT_DECODE_FAILED");
                return false;
            }
            out.push_back(decoded);
            return true;
        };
        LogFn log = [this](const std::string& message) { logs.push_back(message); };
        core = std::make_unique<WorkerCore>(std::move(backend), send, log);
    }

    bool feed(const Frame& f, const Limits& limits = kHardLimits) {
        auto body = encode_input(f, limits);
        return core->handle_frame(body);
    }

    bool feed_raw(const std::vector<uint8_t>& body) { return core->handle_frame(body); }

    bool hello(RtcRole role = RtcRole::Offerer, uint8_t minor = 1, Limits limits = kHardLimits) {
        bool keep = feed(make_hello(role, minor, limits));
        REQUIRE(!out.empty());
        REQUIRE(out.front().type == FrameType::Accepted);
        return keep;
    }

    std::vector<Frame> take() {
        auto copy = std::move(out);
        out.clear();
        return copy;
    }

    std::vector<Frame> of_type(FrameType type) const {
        std::vector<Frame> result;
        for (const auto& f : out) {
            if (f.type == type) result.push_back(f);
        }
        return result;
    }

    size_t count(FrameType type) const { return of_type(type).size(); }

    Frame last(FrameType type) const {
        auto list = of_type(type);
        REQUIRE(!list.empty());
        return list.back();
    }

    bool open_session(RtcRole role = RtcRole::Offerer) {
        REQUIRE(hello(role));
        out.clear();
        if (role == RtcRole::Offerer) {
            REQUIRE(feed(make_simple(FrameType::Offer)));
            REQUIRE(feed(make_sdp(FrameType::ApplyAnswer, "v=0\r\n")));
        } else {
            REQUIRE(feed(make_sdp(FrameType::AcceptOffer, "v=0\r\n")));
        }
        fake->open_channels();
        return true;
    }
};

void test_protocol_roundtrip_and_golden_vectors() {
    // Golden vectors shared byte-for-byte with RtcWireTest.kt.
    const Frame hello = make_hello();
    std::vector<uint8_t> body;
    std::string err;
    REQUIRE(encode_frame(hello, kHardLimits, body, &err));
    REQUIRE(to_hex(body) ==
            "010101000000000b786d757369632d746573740000000777696e646f777300000003783634000000057274632d31000400"
            "0000037274630000000978612d62696e6172790000000778632d74657874000000076c616e2d6963650000002030313233"
            "343536373839616263646566303132333435363738396162636465660001000000008018000020000000800000000000"
            "00100000");
    Frame decoded;
    REQUIRE(decode_frame(body.data(), body.size(), kHardLimits, decoded, &err));
    REQUIRE(decoded.type == FrameType::Hello);
    REQUIRE(decoded.hello.minor == 1);
    REQUIRE(decoded.hello.role == RtcRole::Offerer);
    REQUIRE(decoded.hello.features.size() == 4);
    REQUIRE(decoded.hello.nonce == hello.hello.nonce);
    REQUIRE(decoded.hello.limits.max_xa_frame_bytes == kMaxXaFrameBytes);

    const Frame ice = make_ice(FrameType::AddRemoteIce, "candidate:1 1 udp 1 192.168.1.5 5000 typ host");
    REQUIRE(encode_frame(ice, kHardLimits, body, &err));
    REQUIRE(to_hex(body) ==
            "130000002d63616e6469646174653a312031207564702031203139322e3136382e312e3520353030302074797020686f7374"
            "01000000013000000000");
    REQUIRE(decode_frame(body.data(), body.size(), kHardLimits, decoded, &err));
    REQUIRE(decoded.type == FrameType::AddRemoteIce);
    REQUIRE(decoded.ice.has_mid && decoded.ice.mid == "0");

    Frame result;
    result.type = FrameType::XaResult;
    result.flag = true;
    result.buffered = 4096;
    REQUIRE(encode_frame(result, kHardLimits, body, &err));
    REQUIRE(to_hex(body) == "32010000000000001000");
    REQUIRE(decode_frame(body.data(), body.size(), kHardLimits, decoded, &err));
    REQUIRE(decoded.type == FrameType::XaResult && decoded.flag && decoded.buffered == 4096);

    Frame state;
    state.type = FrameType::State;
    state.state = LinkState::Open;
    REQUIRE(encode_frame(state, kHardLimits, body, &err));
    REQUIRE(to_hex(body) == "2402");

    // Every frame type round-trips.
    Frame accepted;
    accepted.type = FrameType::Accepted;
    accepted.accepted.major = 1;
    accepted.accepted.minor = 1;
    accepted.accepted.nonce = "n";
    accepted.accepted.features = {"rtc"};
    accepted.accepted.limits = kHardLimits;
    Frame error;
    error.type = FrameType::Error;
    error.code = 7;
    error.message = "bad";
    Frame sdp = make_sdp(FrameType::SdpAnswer, "v=0\r\n");
    Frame local_ice = make_ice(FrameType::LocalIce, "candidate:x", false, "", 1);
    Frame xa = make_xa({1, 2, 3});
    Frame xc = make_xc("hello");
    Frame buffered;
    buffered.type = FrameType::XaBuffered;
    buffered.buffered = 99;
    const std::vector<Frame> all = {
        accepted, error, make_simple(FrameType::Offer), make_sdp(FrameType::AcceptOffer, "o"),
        sdp, make_sdp(FrameType::ApplyAnswer, "a"), make_sdp(FrameType::SdpOffer, "o"), ice,
        make_simple(FrameType::Close), make_simple(FrameType::Reset), make_simple(FrameType::LocalIceEnd),
        state, xa, xc, result, buffered,
    };
    for (const auto& original : all) {
        REQUIRE(encode_frame(original, kHardLimits, body, &err));
        REQUIRE(decode_frame(body.data(), body.size(), kHardLimits, decoded, &err));
        REQUIRE(decoded.type == original.type);
    }
}

void test_protocol_rejects_malformed_and_oversized() {
    std::string err;
    Frame f;
    // Empty / unknown / truncated / trailing bytes.
    REQUIRE(!decode_frame(nullptr, 0, kHardLimits, f, &err));
    std::vector<uint8_t> raw = {0x7F};
    REQUIRE(!decode_frame(raw.data(), raw.size(), kHardLimits, f, &err));
    raw = {static_cast<uint8_t>(FrameType::State), 2, 0};
    REQUIRE(!decode_frame(raw.data(), raw.size(), kHardLimits, f, &err));
    raw = {static_cast<uint8_t>(FrameType::State)};
    REQUIRE(!decode_frame(raw.data(), raw.size(), kHardLimits, f, &err));
    raw = {static_cast<uint8_t>(FrameType::State), 9};
    REQUIRE(!decode_frame(raw.data(), raw.size(), kHardLimits, f, &err));

    // Frame cap and negotiated limits.
    std::vector<uint8_t> huge(kMaxFrameBody + 1, 0x30);
    REQUIRE(!decode_frame(huge.data(), huge.size(), kHardLimits, f, &err));
    Limits small_limits = kHardLimits;
    small_limits.max_xa_frame_bytes = 1024;
    std::vector<uint8_t> xa_1025(1025, 1);
    std::vector<uint8_t> body;
    REQUIRE(encode_frame(make_xa(xa_1025), kHardLimits, body, &err));
    REQUIRE(!decode_frame(body.data(), body.size(), small_limits, f, &err));

    // Zero-length XA and oversized XA / XC.
    raw = {static_cast<uint8_t>(FrameType::XaData)};
    REQUIRE(!decode_frame(raw.data(), raw.size(), kHardLimits, f, &err));
    std::vector<uint8_t> xa_oversize(kMaxXaFrameBytes + 1, 1);
    std::vector<uint8_t> xa_body;
    xa_body.push_back(static_cast<uint8_t>(FrameType::XaData));
    xa_body.insert(xa_body.end(), xa_oversize.begin(), xa_oversize.end());
    REQUIRE(!decode_frame(xa_body.data(), xa_body.size(), kHardLimits, f, &err));
    std::vector<uint8_t> xc_body = {static_cast<uint8_t>(FrameType::XcText)};
    xc_body.insert(xc_body.end(), kMaxXcBytes + 1, 'a');
    REQUIRE(!decode_frame(xc_body.data(), xc_body.size(), kHardLimits, f, &err));

    // Invalid UTF-8 and embedded NUL in text/strings.
    std::vector<uint8_t> bad_utf8 = {static_cast<uint8_t>(FrameType::XcText), 0xC0, 0xAF};
    REQUIRE(!decode_frame(bad_utf8.data(), bad_utf8.size(), kHardLimits, f, &err));
    std::vector<uint8_t> truncated_utf8 = {static_cast<uint8_t>(FrameType::XcText), 0xE2, 0x82};
    REQUIRE(!decode_frame(truncated_utf8.data(), truncated_utf8.size(), kHardLimits, f, &err));
    std::vector<uint8_t> surrogate_utf8 = {static_cast<uint8_t>(FrameType::XcText), 0xED, 0xA0, 0x80};
    REQUIRE(!decode_frame(surrogate_utf8.data(), surrogate_utf8.size(), kHardLimits, f, &err));
    std::vector<uint8_t> nul_text = {static_cast<uint8_t>(FrameType::XcText), 'a', 0, 'b'};
    REQUIRE(!decode_frame(nul_text.data(), nul_text.size(), kHardLimits, f, &err));
    REQUIRE(valid_utf8(reinterpret_cast<const uint8_t*>("ok\xC3\xA9"), 4));
    REQUIRE(!valid_utf8(reinterpret_cast<const uint8_t*>("\xFF"), 1));

    // String caps (nonce/features/message/SDP/candidate).
    Frame h = make_hello();
    h.hello.nonce = std::string(65, 'a');
    REQUIRE(!encode_frame(h, kHardLimits, body, &err));
    Frame m;
    m.type = FrameType::Error;
    m.code = 1;
    m.message = std::string(kMaxMessageBytes + 1, 'm');
    REQUIRE(!encode_frame(m, kHardLimits, body, &err));
    Frame s = make_sdp(FrameType::SdpOffer, std::string(kMaxSdpBytes + 1, 's'));
    REQUIRE(!encode_frame(s, kHardLimits, body, &err));
    Frame c = make_ice(FrameType::AddRemoteIce, std::string(kMaxCandidateBytes + 1, 'c'));
    REQUIRE(!encode_frame(c, kHardLimits, body, &err));
    c = make_ice(FrameType::AddRemoteIce, "x", true, std::string(kMaxMidBytes + 1, 'm'));
    REQUIRE(!encode_frame(c, kHardLimits, body, &err));
    c = make_ice(FrameType::AddRemoteIce, "x", true, "0", -1);
    REQUIRE(!encode_frame(c, kHardLimits, body, &err));
    c = make_ice(FrameType::AddRemoteIce, "x", true, "0", kMaxMlineIndex + 1);
    REQUIRE(!encode_frame(c, kHardLimits, body, &err));
    Frame b;
    b.type = FrameType::XaBuffered;
    b.buffered = kMaxBufferedReport + 1;
    REQUIRE(!encode_frame(b, kHardLimits, body, &err));
    Frame flag;
    flag.type = FrameType::XaResult;
    flag.flag = true;
    flag.buffered = 0;
    REQUIRE(encode_frame(flag, kHardLimits, body, &err));
    // Corrupt the accepted flag byte to 2.
    REQUIRE(body.size() == 10 && body[0] == 0x32);
    body[1] = 2;
    REQUIRE(!decode_frame(body.data(), body.size(), kHardLimits, f, &err));

    // Limits validation and tightening.
    Limits l;
    REQUIRE(limits_request_valid(l));
    l.max_frame_bytes = 0;
    REQUIRE(!limits_request_valid(l));
    l = kHardLimits;
    l.max_xa_frame_bytes = 1023;
    REQUIRE(!limits_request_valid(l));
    Limits requested = kHardLimits;
    requested.max_frame_bytes = 1000000;
    requested.max_xa_frame_bytes = 1000000;
    requested.max_xc_bytes = 1000000;
    requested.max_sdp_bytes = 1000000;
    requested.max_xa_buffered_bytes = 100000000;
    Limits tightened = tighten_limits(requested);
    REQUIRE(tightened.max_frame_bytes == kMaxFrameBody);
    REQUIRE(tightened.max_xa_frame_bytes == kMaxXaFrameBytes);
    REQUIRE(tightened.max_xc_bytes == kMaxXcBytes);
    REQUIRE(tightened.max_sdp_bytes == kMaxSdpBytes);
    REQUIRE(tightened.max_xa_buffered_bytes == kMaxXaBufferedBytes);
}

void test_ice_policy_matches_shared_filter() {
    const std::vector<std::string> local = {"192.168.1.5", "fd12:3456:789a::5"};
    REQUIRE(is_host_candidate(""));
    REQUIRE(!is_host_candidate(" "));
    REQUIRE(!is_host_candidate("   "));
    REQUIRE(is_host_candidate("candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host"));
    REQUIRE(is_host_candidate("candidate:2 1 udp 2130706431 192.168.1.5 50001 typ HOST"));
    REQUIRE(is_host_candidate("candidate:3 1 udp 2130706431 fe80::1 50002 typ host generation 0"));
    REQUIRE(is_host_candidate("candidate:4 1 udp 1 fd12:3456:789a::99 5000 typ host", &local));
    REQUIRE(is_host_candidate("candidate:5 1 udp 1 fe80::1%wlan0 5000 typ host", &local));
    REQUIRE(is_host_candidate("candidate:6 1 udp 1 peer.local 5000 typ host", &local));
    REQUIRE(is_host_candidate("candidate:7 1 udp 1 PEER.LOCAL 5000 typ host", &local));
    REQUIRE(is_host_candidate("candidate:8 1 udp 1 ::ffff:192.168.1.9 5000 typ host"));

    REQUIRE(!is_host_candidate("candidate:10 1 udp 1686052607 203.0.113.5 50003 typ srflx raddr 192.168.1.5 rport 50000"));
    REQUIRE(!is_host_candidate("candidate:11 1 udp 41885439 198.51.100.7 50004 typ relay raddr 0.0.0.0 rport 0"));
    REQUIRE(!is_host_candidate("candidate:12 1 udp 1694498815 192.168.1.5 50005 typ prflx raddr 10.0.0.1 rport 1234"));
    REQUIRE(!is_host_candidate("candidate:1 1 udp 1 192.168.1.5 50000"));
    REQUIRE(!is_host_candidate("typ"));
    REQUIRE(!is_host_candidate("candidate:1 1 udp 1 192.168.1.5 50000 typ"));
    REQUIRE(!is_host_candidate("garbage without typ token"));
    REQUIRE(!is_host_candidate("candidate:13 1 udp 1 100.64.0.1 5000 typ host", &local));
    REQUIRE(!is_host_candidate("candidate:14 1 udp 1 127.0.0.1 5000 typ host", &local));
    REQUIRE(!is_host_candidate("candidate:15 1 udp 1 ::1 5000 typ host", &local));
    REQUIRE(!is_host_candidate("candidate:16 1 udp 1 :: 5000 typ host", &local));
    REQUIRE(!is_host_candidate("candidate:17 1 udp 1 0.0.0.0 5000 typ host", &local));
    REQUIRE(!is_host_candidate("candidate:18 1 udp 1 224.0.0.1 5000 typ host", &local));
    REQUIRE(!is_host_candidate("candidate:19 1 udp 1 8.8.8.8 5000 typ host", &local));
    REQUIRE(!is_host_candidate("candidate:20 1 udp 1 10.0.0.5 5000 typ host", &local));
    REQUIRE(!is_host_candidate("candidate:21 1 udp 1 fd99::1 5000 typ host", &local));
    REQUIRE(!is_host_candidate("candidate:22 1 udp 1 ff02::1 5000 typ host", &local));

    const std::string sdp =
        "v=0\r\n"
        "o=- 1 2 IN IP4 192.168.1.5\r\n"
        "a=candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host\r\n"
        "a=candidate:2 1 udp 1686052607 203.0.113.5 50003 typ srflx raddr 192.168.1.5 rport 50000\r\n"
        "a=candidate:3 1 udp 1694498815 192.168.1.5 50005 typ prflx\r\n"
        "a=candidate:4 1 udp 41885439 198.51.100.7 50004 typ relay\r\n"
        "a=end-of-candidates\r\n"
        "";
    const std::string filtered = lan_only_sdp(sdp);
    REQUIRE(filtered ==
            "v=0\r\n"
            "o=- 1 2 IN IP4 192.168.1.5\r\n"
            "a=candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host\r\n"
            "a=end-of-candidates\r\n");
    REQUIRE(lan_only_sdp("v=0\na=candidate:1 1 udp 1 10.0.0.2 1 typ srflx\n") == "v=0\r\n");
    REQUIRE(lan_only_sdp("") == "\r\n");
}

void test_hello_negotiation_and_unavailable_backend() {
    {
        Harness h;
        REQUIRE(h.feed(make_hello(RtcRole::Offerer, 2)));
        Frame acc = h.out.back();
        REQUIRE(acc.type == FrameType::Accepted);
        REQUIRE(acc.accepted.major == 1);
        REQUIRE(acc.accepted.minor == 1);  // lower compatible minor
        REQUIRE(acc.accepted.nonce == make_hello().hello.nonce);
        REQUIRE(acc.accepted.features.size() == 4);
        REQUIRE(acc.accepted.limits.max_frame_bytes == kMaxFrameBody);
        REQUIRE(h.core->hello_done());
        REQUIRE(!h.logs.empty());
    }
    {
        Harness h;
        Limits req = kHardLimits;
        req.max_frame_bytes = 100000;
        req.max_xa_frame_bytes = 100000;
        req.max_xc_bytes = 100000;
        req.max_sdp_bytes = 100000;
        req.max_xa_buffered_bytes = 100000000;
        REQUIRE(h.feed(make_hello(RtcRole::Answerer, 1, req)));
        REQUIRE(h.out.back().type == FrameType::Accepted);
        REQUIRE(h.out.back().accepted.limits.max_frame_bytes == kMaxFrameBody);
        REQUIRE(h.out.back().accepted.limits.max_xa_buffered_bytes == kMaxXaBufferedBytes);
    }
    {
        Harness h;
        Frame f = make_hello();
        f.hello.major = 2;
        REQUIRE(!h.feed(f));
        REQUIRE(h.count(FrameType::Rejected) == 1);
        REQUIRE(h.last(FrameType::Rejected).code == static_cast<uint16_t>(RejectCode::UnsupportedMajor));
        REQUIRE(h.core->should_stop());
    }
    {
        Harness h;
        REQUIRE(!h.feed(make_simple(FrameType::Offer)));
        REQUIRE(h.last(FrameType::Rejected).code == static_cast<uint16_t>(RejectCode::ProtocolError));
    }
    {
        Harness h;
        REQUIRE(!h.feed(make_hello(RtcRole::Offerer, 0)));
        REQUIRE(h.last(FrameType::Rejected).code == static_cast<uint16_t>(RejectCode::InvalidHello));
    }
    {
        Harness h;
        Limits bad = kHardLimits;
        bad.max_xa_buffered_bytes = 0;
        REQUIRE(!h.feed(make_hello(RtcRole::Offerer, 1, bad)));
        REQUIRE(h.last(FrameType::Rejected).code == static_cast<uint16_t>(RejectCode::LimitInvalid));
    }
    {
        Harness h;
        Limits bad = kHardLimits;
        bad.max_xa_frame_bytes = 1023;
        REQUIRE(!h.feed(make_hello(RtcRole::Offerer, 1, bad)));
        REQUIRE(h.last(FrameType::Rejected).code == static_cast<uint16_t>(RejectCode::LimitInvalid));
    }
    {
        Harness h;
        Frame f = make_hello();
        f.hello.features = {"xa-binary"};
        REQUIRE(!h.feed(f));
        REQUIRE(h.last(FrameType::Rejected).code == static_cast<uint16_t>(RejectCode::FeatureMissing));
    }
    {
        Harness h;
        Frame f = make_hello();
        f.hello.features.push_back("unknown-feature");
        REQUIRE(!h.feed(f));
        REQUIRE(h.last(FrameType::Rejected).code == static_cast<uint16_t>(RejectCode::FeatureMissing));
    }
    {
        Harness h;
        h.fake->available_value = false;
        REQUIRE(!h.feed(make_hello()));
        REQUIRE(h.last(FrameType::Rejected).code == static_cast<uint16_t>(RejectCode::BackendUnavailable));
    }
    {
        // A worker built without libdatachannel/fake rejects the handshake honestly.
        std::vector<Frame> out;
        auto send = [&out](const std::vector<uint8_t>& body) {
            Frame fr;
            if (!decode_output(body, fr)) return false;
            out.push_back(fr);
            return true;
        };
        WorkerCore core(make_unavailable_backend(), send, {});
        REQUIRE(!core.handle_frame(encode_input(make_hello())));
        REQUIRE(out.size() == 1 && out[0].type == FrameType::Rejected);
        REQUIRE(out[0].code == static_cast<uint16_t>(RejectCode::BackendUnavailable));
    }
    {
        Harness h;
        REQUIRE(h.hello());
        h.out.clear();
        REQUIRE(!h.feed(make_hello()));
        REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::ProtocolError));
    }
}

void test_offerer_ice_channels_and_data() {
    Harness h;
    REQUIRE(h.hello(RtcRole::Offerer));
    h.out.clear();
    REQUIRE(h.feed(make_simple(FrameType::Offer)));
    // Worker emits Connecting first, then local SDP + host candidate + end.
    REQUIRE(!h.out.empty());
    REQUIRE(h.out[0].type == FrameType::State && h.out[0].state == LinkState::Connecting);
    REQUIRE(h.count(FrameType::SdpOffer) == 1);
    const std::string offer_sdp = h.last(FrameType::SdpOffer).sdp;
    REQUIRE(offer_sdp.find("192.168.1.5") != std::string::npos);
    REQUIRE(offer_sdp.find("srflx") == std::string::npos);
    REQUIRE(offer_sdp.find("relay") == std::string::npos);
    REQUIRE(h.count(FrameType::LocalIce) == 1);
    REQUIRE(h.last(FrameType::LocalIce).ice.candidate.find("typ host") != std::string::npos);
    REQUIRE(h.count(FrameType::LocalIceEnd) == 1);
    REQUIRE(h.count(FrameType::State) == 1);

    // Remote answer SDP is LAN-filtered before reaching the backend.
    h.out.clear();
    const std::string answer_sdp =
        "v=0\r\n"
        "a=candidate:1 1 udp 1 192.168.1.5 51000 typ host\r\n"
        "a=candidate:2 1 udp 1 198.51.100.7 51001 typ relay\r\n";
    REQUIRE(h.feed(make_sdp(FrameType::ApplyAnswer, answer_sdp)));
    REQUIRE(h.fake->applied_answers.size() == 1);
    REQUIRE(h.fake->applied_answers[0].find("relay") == std::string::npos);
    REQUIRE(h.fake->applied_answers[0].find("typ host") != std::string::npos);
    REQUIRE(h.fake->applied_answers[0].size() >= 2);

    // Remote ICE candidates: blank/non-host are ignored, host is forwarded.
    h.out.clear();
    REQUIRE(h.feed(make_ice(FrameType::AddRemoteIce, "")));
    REQUIRE(h.feed(make_ice(FrameType::AddRemoteIce, "candidate:2 1 udp 1 203.0.113.5 50001 typ srflx")));
    REQUIRE(h.feed(make_ice(FrameType::AddRemoteIce, "candidate:3 1 udp 1 198.51.100.7 50002 typ relay")));
    REQUIRE(h.fake->remote_candidates.empty());
    REQUIRE(h.feed(make_ice(FrameType::AddRemoteIce, "candidate:1 1 udp 1 192.168.1.5 50000 typ host")));
    REQUIRE(h.fake->remote_candidates.size() == 1);
    REQUIRE(h.fake->remote_candidates[0].candidate.find("192.168.1.5") != std::string::npos);

    // OPEN only after both channels are open.
    h.out.clear();
    h.fake->open_xa();
    REQUIRE(h.count(FrameType::State) == 0);
    h.fake->open_xc();
    REQUIRE(h.count(FrameType::State) == 1);
    REQUIRE(h.last(FrameType::State).state == LinkState::Open);

    // Host -> worker XA/XC.
    const std::vector<uint8_t> xa = {0x58, 1, 2, 3};
    REQUIRE(h.feed(make_xa(xa)));
    REQUIRE(h.fake->sent_xa.size() == 1 && h.fake->sent_xa[0] == xa);
    REQUIRE(h.count(FrameType::XaResult) == 1);
    REQUIRE(h.last(FrameType::XaResult).flag == true);
    REQUIRE(h.last(FrameType::XaResult).buffered == xa.size());
    REQUIRE(h.feed(make_xc("{\"t\":\"job.open\"}")));
    REQUIRE(h.fake->sent_xc.size() == 1 && h.fake->sent_xc[0] == "{\"t\":\"job.open\"}");

    // Backend -> worker XA/XC.
    h.out.clear();
    h.fake->deliver_xa(xa);
    REQUIRE(h.count(FrameType::XaData) == 1);
    REQUIRE(h.last(FrameType::XaData).bytes == xa);
    h.fake->deliver_xc("host.state");
    REQUIRE(h.count(FrameType::XcText) == 1);
    REQUIRE(h.last(FrameType::XcText).text == "host.state");

    // Ordering/strictness: second answer and wrong-role frames fail.
    REQUIRE(!h.feed(make_sdp(FrameType::ApplyAnswer, "v=0\r\n")));
    REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::SessionState));
}

void test_answerer_flow_and_policy() {
    Harness h;
    REQUIRE(h.hello(RtcRole::Answerer));
    h.out.clear();
    const std::string offer =
        "v=0\r\n"
        "a=candidate:1 1 udp 1 192.168.1.5 50000 typ host\r\n"
        "a=candidate:2 1 udp 1 203.0.113.5 50001 typ srflx\r\n"
        "a=candidate:3 1 udp 1 198.51.100.7 50002 typ relay\r\n";
    REQUIRE(h.feed(make_sdp(FrameType::AcceptOffer, offer)));
    REQUIRE(h.fake->accepted_offers.size() == 1);
    REQUIRE(h.fake->accepted_offers[0].find("srflx") == std::string::npos);
    REQUIRE(h.fake->accepted_offers[0].find("relay") == std::string::npos);
    REQUIRE(h.fake->accepted_offers[0].find("typ host") != std::string::npos);
    REQUIRE(h.count(FrameType::SdpAnswer) == 1);
    const std::string answer = h.last(FrameType::SdpAnswer).sdp;
    REQUIRE(answer.find("192.168.1.5") != std::string::npos);
    REQUIRE(answer.find("relay") == std::string::npos);
    REQUIRE(h.count(FrameType::LocalIce) == 1);
    REQUIRE(h.count(FrameType::LocalIceEnd) == 1);
    REQUIRE(h.last(FrameType::State).state == LinkState::Connecting);

    h.fake->open_channels();
    REQUIRE(h.last(FrameType::State).state == LinkState::Open);
    REQUIRE(h.feed(make_ice(FrameType::AddRemoteIce, "candidate:4 1 udp 1 10.1.2.3 5000 typ host")));
    REQUIRE(h.fake->remote_candidates.size() == 1);
    REQUIRE(h.feed(make_ice(FrameType::AddRemoteIce, "candidate:5 1 udp 1 8.8.8.8 5000 typ host")));
    REQUIRE(h.fake->remote_candidates.size() == 1);

    // Answerer rejects Offer/ApplyAnswer controls.
    REQUIRE(!h.feed(make_simple(FrameType::Offer)));
    REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::ProtocolError));
}

void test_xa_backpressure_and_bounds() {
    Harness h;
    REQUIRE(h.open_session(RtcRole::Offerer));
    h.out.clear();
    // Fill the fake backend toward the 1 MiB cap.
    const std::vector<uint8_t> chunk(kMaxXaFrameBytes, 0x5A);
    const int per_mib = static_cast<int>(kMaxXaBufferedBytes / kMaxXaFrameBytes);
    for (int i = 0; i < per_mib; ++i) {
        REQUIRE(h.feed(make_xa(chunk)));
        REQUIRE(h.last(FrameType::XaResult).flag == true);
    }
    const uint64_t buffered = h.fake->buffered;
    REQUIRE(buffered <= kMaxXaBufferedBytes);
    REQUIRE(kMaxXaBufferedBytes - buffered < kMaxXaFrameBytes);
    // The next full frame cannot fit: rejected with a buffered report, not forwarded.
    const size_t sent_before = h.fake->sent_xa.size();
    REQUIRE(h.feed(make_xa(chunk)));
    REQUIRE(h.last(FrameType::XaResult).flag == false);
    REQUIRE(h.last(FrameType::XaResult).buffered == buffered);
    REQUIRE(h.fake->sent_xa.size() == sent_before);

    // Drain -> poll emits XaBuffered(0), then sending resumes.
    h.fake->drain_buffered();
    h.out.clear();
    h.core->poll();
    REQUIRE(h.count(FrameType::XaBuffered) == 1);
    REQUIRE(h.last(FrameType::XaBuffered).buffered == 0);
    REQUIRE(h.feed(make_xa({1, 2, 3})));
    REQUIRE(h.last(FrameType::XaResult).flag == true);
    REQUIRE(h.fake->sent_xa.size() == sent_before + 1);

    // XA before open is a protocol error.
    Harness h2;
    REQUIRE(h2.hello(RtcRole::Offerer));
    REQUIRE(h2.feed(make_simple(FrameType::Offer)));
    h2.out.clear();
    REQUIRE(!h2.feed(make_xa({1, 2, 3})));
    REQUIRE(h2.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::SessionState));
}

void test_malformed_traffic_and_backend_failures() {
    {
        Harness h;
        REQUIRE(h.hello());
        h.out.clear();
        std::vector<uint8_t> malformed = {0x7F};
        REQUIRE(!h.feed_raw(malformed));
        REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::Malformed));
        REQUIRE(h.core->should_stop());
    }
    {
        Harness h;
        REQUIRE(h.hello());
        h.out.clear();
        std::vector<uint8_t> xa_too_big(1 + kMaxXaFrameBytes + 1, 1);
        xa_too_big[0] = static_cast<uint8_t>(FrameType::XaData);
        REQUIRE(!h.feed_raw(xa_too_big));
        REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::Malformed));
    }
    {
        Harness h;
        REQUIRE(h.hello());
        h.out.clear();
        std::vector<uint8_t> bad_xc = {static_cast<uint8_t>(FrameType::XcText), 0xFF};
        REQUIRE(!h.feed_raw(bad_xc));
        REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::Malformed));
    }
    {
        Harness h;
        REQUIRE(h.hello());
        h.out.clear();
        // Worker-only frame sent by host is rejected.
        Frame state;
        state.type = FrameType::State;
        state.state = LinkState::Open;
        REQUIRE(!h.feed(state));
        REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::ProtocolError));
    }
    {
        Harness h;
        REQUIRE(h.hello());
        h.out.clear();
        h.core->handle_bad_frame();
        REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::Malformed));
        REQUIRE(h.core->should_stop());
    }
    {
        Harness h;
        REQUIRE(h.hello());
        h.out.clear();
        REQUIRE(h.feed(make_simple(FrameType::Offer)));
        h.fake->open_channels();
        h.out.clear();
        // Non-LAN local candidate is dropped silently; valid host candidate is emitted.
        IceCandidate bad;
        bad.candidate = "candidate:9 1 udp 1 203.0.113.9 5000 typ srflx";
        bad.has_mid = true;
        bad.mid = "0";
        h.fake->emit_local_candidate(bad);
        REQUIRE(h.count(FrameType::LocalIce) == 0);
        IceCandidate good;
        good.candidate = "candidate:10 1 udp 1 10.0.0.8 5000 typ host";
        good.has_mid = true;
        good.mid = "0";
        h.fake->emit_local_candidate(good);
        REQUIRE(h.count(FrameType::LocalIce) == 1);
        // Backend invalid XC (NUL) fails safely.
        h.fake->deliver_xc(std::string("bad\0text", 8));
        REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::Malformed));
        REQUIRE(h.core->should_stop());
    }
    {
        Harness h;
        REQUIRE(h.hello());
        REQUIRE(h.feed(make_simple(FrameType::Offer)));
        h.out.clear();
        h.fake->fail_connection();
        REQUIRE(h.count(FrameType::State) == 1 && h.last(FrameType::State).state == LinkState::Failed);
        REQUIRE(h.fake->close_count == 1);
        REQUIRE(h.core->should_stop());
    }
    {
        Harness h;
        REQUIRE(h.open_session());
        h.out.clear();
        h.fake->close_channel(true);
        REQUIRE(h.count(FrameType::State) == 1 && h.last(FrameType::State).state == LinkState::Failed);
        REQUIRE(h.fake->close_count == 1);
    }
    {
        Harness h;
        REQUIRE(h.hello());
        REQUIRE(h.feed(make_simple(FrameType::Offer)));
        h.out.clear();
        h.fake->close_connection();
        REQUIRE(h.count(FrameType::State) == 1 && h.last(FrameType::State).state == LinkState::Closed);
    }
    {
        // Output send failure terminates the worker instead of growing memory.
        Harness h;
        REQUIRE(h.hello());
        REQUIRE(h.feed(make_simple(FrameType::Offer)));
        h.fake->open_channels();
        h.out.clear();
        h.send_result = false;
        REQUIRE(h.feed(make_xa({1, 2, 3})) == false);
        REQUIRE(h.core->should_stop());
    }
}

void test_close_reset_and_reconnect() {
    {
        Harness h;
        REQUIRE(h.open_session());
        h.out.clear();
        REQUIRE(!h.feed(make_simple(FrameType::Close)));
        REQUIRE(h.last(FrameType::State).state == LinkState::Closed);
        REQUIRE(h.fake->close_count == 1);
        REQUIRE(h.core->should_stop());
        // Extra shutdown is idempotent and does not double-close the backend.
        h.core->shutdown();
        h.core->shutdown();
        REQUIRE(h.fake->close_count == 1);
        REQUIRE(!h.core->handle_frame(encode_input(make_simple(FrameType::Offer))));
    }
    {
        // Cancellation/close while negotiating (before channels open) closes the backend once.
        Harness h;
        REQUIRE(h.hello());
        REQUIRE(h.feed(make_simple(FrameType::Offer)));
        h.out.clear();
        REQUIRE(!h.feed(make_simple(FrameType::Close)));
        REQUIRE(h.last(FrameType::State).state == LinkState::Closed);
        REQUIRE(h.fake->close_count == 1);
        REQUIRE(h.fake->sent_xa.empty());
        REQUIRE(h.core->should_stop());
    }
    {
        Harness h;
        REQUIRE(h.open_session());
        h.out.clear();
        REQUIRE(h.feed(make_simple(FrameType::Reset)));
        REQUIRE(h.last(FrameType::State).state == LinkState::New);
        REQUIRE(h.core->reset_count() == 1);
        REQUIRE(h.fake->close_count == 1);
        // Re-offer on the same worker: a new backend session starts.
        REQUIRE(h.feed(make_simple(FrameType::Offer)));
        REQUIRE(h.fake->start_count == 2);
        REQUIRE(h.fake->create_offer_count == 2);
        REQUIRE(h.count(FrameType::SdpOffer) == 1);
        h.fake->open_channels();
        REQUIRE(h.last(FrameType::State).state == LinkState::Open);
        // Reset budget is bounded (4), the 5th fails with RATE_LIMITED.
        for (int i = 0; i < 3; ++i) REQUIRE(h.feed(make_simple(FrameType::Reset)));
        REQUIRE(h.core->reset_count() == 4);
        REQUIRE(!h.feed(make_simple(FrameType::Reset)));
        REQUIRE(h.last(FrameType::Error).code == static_cast<uint16_t>(RejectCode::RateLimited));
        REQUIRE(h.core->should_stop());
    }
    {
        Harness h;
        REQUIRE(h.hello());
        h.out.clear();
        h.core->on_transport_closed();
        REQUIRE(h.core->should_stop());
        h.core->shutdown();
        REQUIRE(h.fake->close_count <= 1);
    }
}

void test_stream_loop_termination_and_redaction() {
    auto frame_to_stream = [](const std::vector<uint8_t>& body) {
        std::string s;
        const uint32_t len = static_cast<uint32_t>(body.size());
        s.push_back(static_cast<char>((len >> 24) & 0xFF));
        s.push_back(static_cast<char>((len >> 16) & 0xFF));
        s.push_back(static_cast<char>((len >> 8) & 0xFF));
        s.push_back(static_cast<char>(len & 0xFF));
        s.append(reinterpret_cast<const char*>(body.data()), body.size());
        return s;
    };
    auto parse_stream = [](const std::string& bytes) {
        std::vector<Frame> frames;
        size_t i = 0;
        while (i + 4 <= bytes.size()) {
            auto u8 = [&](size_t k) { return static_cast<uint8_t>(bytes[k]); };
            const uint32_t len = (static_cast<uint32_t>(u8(i)) << 24) | (static_cast<uint32_t>(u8(i + 1)) << 16) |
                                 (static_cast<uint32_t>(u8(i + 2)) << 8) | static_cast<uint32_t>(u8(i + 3));
            i += 4;
            REQUIRE(len > 0 && len <= kMaxFrameBody);
            REQUIRE(i + len <= bytes.size());
            Frame f;
            std::string err;
            REQUIRE(decode_frame(reinterpret_cast<const uint8_t*>(bytes.data() + i), len, kHardLimits, f, &err));
            frames.push_back(f);
            i += len;
        }
        REQUIRE(i == bytes.size());
        return frames;
    };

    // Full offer session then explicit Close: frames flow, backend closes once, process loop ends.
    {
        auto fake = std::make_unique<FakeBackend>();
        auto close_counter = fake->close_counter;
        fake->auto_open_channels = true;
        fake->echo_xa = true;
        fake->echo_xc = true;
        fake->offer_sdp = "v=0\r\na=SECRET_SDP_MARKER\r\na=candidate:1 1 udp 1 192.168.1.5 5000 typ host\r\n";
        std::string input;
        input += frame_to_stream(encode_input(make_hello()));
        input += frame_to_stream(encode_input(make_simple(FrameType::Offer)));
        input += frame_to_stream(encode_input(make_sdp(FrameType::ApplyAnswer, "v=0\r\n")));
        input += frame_to_stream(encode_input(make_xa({1, 2, 3})));
        input += frame_to_stream(encode_input(make_xc("hello")));
        input += frame_to_stream(encode_input(make_simple(FrameType::Close)));
        std::istringstream in(input);
        std::ostringstream out;
        std::vector<std::string> logs;
        run_worker_stream(in, out, std::move(fake), [&logs](const std::string& s) { logs.push_back(s); });
        REQUIRE(*close_counter == 1);
        const auto frames = parse_stream(out.str());
        REQUIRE(!frames.empty());
        REQUIRE(frames.front().type == FrameType::Accepted);
        REQUIRE(std::any_of(frames.begin(), frames.end(),
                            [](const Frame& f) { return f.type == FrameType::State && f.state == LinkState::Open; }));
        REQUIRE(std::any_of(frames.begin(), frames.end(),
                            [](const Frame& f) { return f.type == FrameType::State && f.state == LinkState::Closed; }));
        REQUIRE(std::any_of(frames.begin(), frames.end(), [](const Frame& f) { return f.type == FrameType::XaData; }));
        REQUIRE(std::any_of(frames.begin(), frames.end(), [](const Frame& f) { return f.type == FrameType::XcText; }));
        // The SDP reaches the host through the framed protocol but never appears in logs/errors.
        REQUIRE(std::any_of(frames.begin(), frames.end(),
                            [](const Frame& f) { return f.type == FrameType::SdpOffer; }));
        for (const auto& line : logs) {
            REQUIRE(line.find("SECRET_SDP_MARKER") == std::string::npos);
            REQUIRE(line.find("192.168.1.5") == std::string::npos);
            REQUIRE(line.find("typ host") == std::string::npos);
        }
    }

    // EOF terminates the worker (parent pipe closed) and closes the backend.
    {
        auto fake = std::make_unique<FakeBackend>();
        auto close_counter = fake->close_counter;
        std::string input = frame_to_stream(encode_input(make_hello()));
        std::istringstream in(input);
        std::ostringstream out;
        run_worker_stream(in, out, std::move(fake), {});
        REQUIRE(*close_counter == 0);  // no backend session was started yet
        const auto frames = parse_stream(out.str());
        REQUIRE(frames.size() == 1 && frames[0].type == FrameType::Accepted);
    }
    {
        // Empty input (immediate EOF) terminates without frames.
        auto fake = std::make_unique<FakeBackend>();
        auto close_counter = fake->close_counter;
        std::istringstream in("");
        std::ostringstream out;
        run_worker_stream(in, out, std::move(fake), {});
        REQUIRE(*close_counter == 0);
        REQUIRE(out.str().empty());
    }
    {
        // Invalid stream length is rejected before allocation and stops the worker.
        auto fake = std::make_unique<FakeBackend>();
        auto close_counter = fake->close_counter;
        std::string input("\xFF\xFF\xFF\xFF", 4);
        std::istringstream in(input);
        std::ostringstream out;
        run_worker_stream(in, out, std::move(fake), {});
        REQUIRE(*close_counter == 0);
        const auto frames = parse_stream(out.str());
        REQUIRE(frames.size() == 1 && frames[0].type == FrameType::Rejected);
        REQUIRE(frames[0].code == static_cast<uint16_t>(RejectCode::Malformed));
    }
    {
        // Partial frame body then EOF is treated as a closed pipe, not a malformed allocation.
        auto fake = std::make_unique<FakeBackend>();
        auto close_counter = fake->close_counter;
        std::string input("\x00\x00\x00\x10\x01", 5);
        std::istringstream in(input);
        std::ostringstream out;
        run_worker_stream(in, out, std::move(fake), {});
        REQUIRE(*close_counter == 0);
        REQUIRE(out.str().empty());
    }
}

#if defined(XMUSIC_HAVE_LIBDATACHANNEL)
void test_libdatachannel_backend_available() {
    auto backend = make_libdatachannel_backend();
    REQUIRE(backend != nullptr);
    REQUIRE(backend->available());
    RtcBackendCallbacks callbacks{};
    REQUIRE(backend->start(RtcRole::Offerer, callbacks));
    backend->close();
}
#endif

void run_test(const char* name, void (*fn)()) {
    try {
        fn();
        std::cout << "PASS " << name << std::endl;
    } catch (const TestFailure&) {
        std::cerr << "FAILED " << name << std::endl;
        ++g_failures;
    } catch (const std::exception& e) {
        std::cerr << "FAILED " << name << " exception: " << e.what() << std::endl;
        ++g_failures;
    }
}

}  // namespace

int main() {
    run_test("protocol_roundtrip_and_golden_vectors", test_protocol_roundtrip_and_golden_vectors);
    run_test("protocol_rejects_malformed_and_oversized", test_protocol_rejects_malformed_and_oversized);
    run_test("ice_policy_matches_shared_filter", test_ice_policy_matches_shared_filter);
    run_test("hello_negotiation_and_unavailable_backend", test_hello_negotiation_and_unavailable_backend);
    run_test("offerer_ice_channels_and_data", test_offerer_ice_channels_and_data);
    run_test("answerer_flow_and_policy", test_answerer_flow_and_policy);
    run_test("xa_backpressure_and_bounds", test_xa_backpressure_and_bounds);
    run_test("malformed_traffic_and_backend_failures", test_malformed_traffic_and_backend_failures);
    run_test("close_reset_and_reconnect", test_close_reset_and_reconnect);
    run_test("stream_loop_termination_and_redaction", test_stream_loop_termination_and_redaction);
#if defined(XMUSIC_HAVE_LIBDATACHANNEL)
    run_test("libdatachannel_backend_available", test_libdatachannel_backend_available);
#endif
    std::cout << (g_checks) << " checks, " << g_failures << " failed tests" << std::endl;
    return g_failures == 0 ? 0 : 1;
}
