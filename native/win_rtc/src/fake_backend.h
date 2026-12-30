// Portable fake RTC backend for worker tests and the test-only worker build. No sockets, no threads, deterministic:
// every event is emitted synchronously from the call that triggers it.
#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "rtc_backend.h"

namespace xrtc {

class FakeBackend : public RtcBackend {
public:
    FakeBackend();

    // Configuration knobs.
    bool available_value = true;
    bool fail_start = false;
    bool fail_create_offer = false;
    bool fail_accept_offer = false;
    bool fail_apply_answer = false;
    bool auto_description = true;
    bool auto_candidates = true;
    bool auto_open_channels = false;
    bool echo_xa = false;
    bool echo_xc = false;
    uint64_t max_send_buffer = kMaxXaBufferedBytes;
    std::string offer_sdp;
    std::string answer_sdp;
    std::vector<IceCandidate> local_candidates;

    // Observations.
    int start_count = 0;
    std::shared_ptr<int> close_counter = std::make_shared<int>(0);
    int close_count = 0;
    int create_offer_count = 0;
    int accept_offer_count = 0;
    int apply_answer_count = 0;
    bool started = false;
    bool xa_open = false;
    bool xc_open = false;
    uint64_t buffered = 0;
    RtcRole role = RtcRole::Offerer;
    std::vector<std::string> accepted_offers;
    std::vector<std::string> applied_answers;
    std::vector<IceCandidate> remote_candidates;
    std::vector<std::vector<uint8_t>> sent_xa;
    std::vector<std::string> sent_xc;

    // Test-driving helpers.
    void open_channels();
    void open_xa();
    void open_xc();
    void close_channel(bool is_binary);
    void fail_connection();
    void close_connection();
    void emit_connecting();
    void deliver_xa(const std::vector<uint8_t>& bytes);
    void deliver_xc(const std::string& text);
    void emit_local_description(bool is_offer, const std::string& sdp);
    void emit_local_candidate(const IceCandidate& candidate);
    void emit_local_candidates_end();
    void drain_buffered() { buffered = 0; }
    void set_buffered(uint64_t bytes) { buffered = bytes; }

    // RtcBackend.
    bool available() override { return available_value; }
    bool start(RtcRole role, const RtcBackendCallbacks& callbacks) override;
    bool create_offer() override;
    bool accept_offer(const std::string& sdp) override;
    bool apply_answer(const std::string& sdp) override;
    bool add_remote_candidate(const IceCandidate& candidate) override;
    bool send_xa(const std::vector<uint8_t>& bytes) override;
    bool send_xc(const std::string& text) override;
    uint64_t xa_buffered() const override { return buffered; }
    void close() override;

private:
    void emit_candidates();

    RtcBackendCallbacks callbacks_;
};

std::unique_ptr<RtcBackend> make_fake_backend();

}  // namespace xrtc
