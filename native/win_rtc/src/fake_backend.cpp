#include "fake_backend.h"

#include <algorithm>

namespace xrtc {

namespace {

IceCandidate cand(const std::string& line) {
    IceCandidate c;
    c.candidate = line;
    c.has_mid = true;
    c.mid = "0";
    c.mline_index = 0;
    return c;
}

}  // namespace

FakeBackend::FakeBackend() {
    offer_sdp =
        "v=0\r\n"
        "o=- 1 2 IN IP4 192.168.1.5\r\n"
        "s=-\r\n"
        "a=candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host\r\n"
        "a=candidate:2 1 udp 1686052607 203.0.113.5 50001 typ srflx raddr 192.168.1.5 rport 50000\r\n"
        "a=candidate:3 1 udp 41885439 198.51.100.7 50002 typ relay raddr 0.0.0.0 rport 0\r\n"
        "a=end-of-candidates\r\n";
    answer_sdp =
        "v=0\r\n"
        "o=- 2 2 IN IP4 192.168.1.5\r\n"
        "s=-\r\n"
        "a=candidate:1 1 udp 2130706431 192.168.1.5 51000 typ host\r\n"
        "a=candidate:2 1 udp 41885439 198.51.100.7 51001 typ relay raddr 0.0.0.0 rport 0\r\n"
        "a=end-of-candidates\r\n";
    local_candidates = {
        cand("candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host"),
        cand("candidate:2 1 udp 1686052607 203.0.113.5 50001 typ srflx raddr 192.168.1.5 rport 50000"),
        cand("candidate:3 1 udp 41885439 198.51.100.7 50002 typ relay raddr 0.0.0.0 rport 0"),
    };
}

void FakeBackend::emit_candidates() {
    for (const auto& c : local_candidates) callbacks_.on_local_candidate(c);
    callbacks_.on_local_candidates_end();
}

bool FakeBackend::start(RtcRole r, const RtcBackendCallbacks& callbacks) {
    ++start_count;
    if (fail_start) return false;
    role = r;
    callbacks_ = callbacks;
    started = true;
    xa_open = false;
    xc_open = false;
    buffered = 0;
    return true;
}

bool FakeBackend::create_offer() {
    ++create_offer_count;
    if (!started || fail_create_offer) return false;
    callbacks_.on_connection_state(BackendConnectionState::Connecting);
    if (auto_description) callbacks_.on_local_description(true, offer_sdp);
    if (auto_candidates) emit_candidates();
    return true;
}

bool FakeBackend::accept_offer(const std::string& sdp) {
    ++accept_offer_count;
    accepted_offers.push_back(sdp);
    if (!started || fail_accept_offer) return false;
    callbacks_.on_connection_state(BackendConnectionState::Connecting);
    if (auto_description) callbacks_.on_local_description(false, answer_sdp);
    if (auto_candidates) emit_candidates();
    if (auto_open_channels) open_channels();
    return true;
}

bool FakeBackend::apply_answer(const std::string& sdp) {
    ++apply_answer_count;
    applied_answers.push_back(sdp);
    if (!started || fail_apply_answer) return false;
    if (auto_open_channels) open_channels();
    return true;
}

bool FakeBackend::add_remote_candidate(const IceCandidate& candidate) {
    if (!started) return false;
    remote_candidates.push_back(candidate);
    return true;
}

bool FakeBackend::send_xa(const std::vector<uint8_t>& bytes) {
    if (!started || !xa_open) return false;
    if (bytes.size() > max_send_buffer || buffered > max_send_buffer - bytes.size()) return false;
    buffered += bytes.size();
    sent_xa.push_back(bytes);
    if (echo_xa) callbacks_.on_xa_message(bytes);
    return true;
}

bool FakeBackend::send_xc(const std::string& text) {
    if (!started || !xc_open) return false;
    sent_xc.push_back(text);
    if (echo_xc) callbacks_.on_xc_message("echo:" + text);
    return true;
}

void FakeBackend::close() {
    ++close_count;
    if (close_counter) ++(*close_counter);
    started = false;
    xa_open = false;
    xc_open = false;
}

void FakeBackend::open_channels() {
    xa_open = true;
    xc_open = true;
    callbacks_.on_data_channel_state(true, true);
    callbacks_.on_data_channel_state(false, true);
}

void FakeBackend::open_xa() {
    xa_open = true;
    callbacks_.on_data_channel_state(true, true);
}

void FakeBackend::open_xc() {
    xc_open = true;
    callbacks_.on_data_channel_state(false, true);
}

void FakeBackend::close_channel(bool is_binary) {
    if (is_binary) xa_open = false;
    else xc_open = false;
    callbacks_.on_data_channel_state(is_binary, false);
}

void FakeBackend::fail_connection() { callbacks_.on_connection_state(BackendConnectionState::Failed); }

void FakeBackend::close_connection() { callbacks_.on_connection_state(BackendConnectionState::Closed); }

void FakeBackend::emit_connecting() { callbacks_.on_connection_state(BackendConnectionState::Connecting); }

void FakeBackend::deliver_xa(const std::vector<uint8_t>& bytes) { callbacks_.on_xa_message(bytes); }

void FakeBackend::deliver_xc(const std::string& text) { callbacks_.on_xc_message(text); }

void FakeBackend::emit_local_description(bool is_offer, const std::string& sdp) {
    callbacks_.on_local_description(is_offer, sdp);
}

void FakeBackend::emit_local_candidate(const IceCandidate& candidate) { callbacks_.on_local_candidate(candidate); }

void FakeBackend::emit_local_candidates_end() { callbacks_.on_local_candidates_end(); }

std::unique_ptr<RtcBackend> make_fake_backend() { return std::make_unique<FakeBackend>(); }

}  // namespace xrtc
