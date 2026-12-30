// Portable worker state machine: framing validation, Hello/Accepted negotiation, offer/answer/ICE relay, data
// channels, backpressure cap, LAN-only policy, reconnect (Reset) and close. Independent of stdio/OS so the fake
// backend can drive it deterministically in tests.
#pragma once

#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "protocol.h"
#include "rtc_backend.h"

namespace xrtc {

using SendFrameFn = std::function<bool(const std::vector<uint8_t>&)>;
using LogFn = std::function<void(const std::string&)>;

class WorkerCore {
public:
    WorkerCore(std::unique_ptr<RtcBackend> backend, SendFrameFn send, LogFn log = {});
    ~WorkerCore();

    WorkerCore(const WorkerCore&) = delete;
    WorkerCore& operator=(const WorkerCore&) = delete;

    // Handles one complete frame body (type included). Returns false when the worker must terminate.
    bool handle_frame(const std::vector<uint8_t>& body);

    // Stream framing error (zero/oversized body length): reports it (redacted) and stops the worker.
    void handle_bad_frame();

    // Parent closed the pipe (EOF): closes the backend and stops without emitting.
    void on_transport_closed();

    // Periodic backend poll (emit XaBuffered when the backend send buffer changed).
    void poll();

    // Stops the backend; called by the main loop after termination.
    void shutdown();

    bool should_stop() const;
    bool hello_done() const;
    LinkState state() const;
    Limits limits() const;
    uint32_t reset_count() const;

private:
    enum class Phase {
        ExpectHello,
        Idle,
        Negotiating,
        Offered,
        AnswerCreated,
        Open,
        Terminal,
    };

    bool handle_frame_locked(const std::vector<uint8_t>& body);
    bool handle_hello_locked(const Frame& frame);
    bool handle_offer_locked();
    bool handle_accept_offer_locked(const Frame& frame);
    bool handle_apply_answer_locked(const Frame& frame);
    bool handle_add_remote_ice_locked(const Frame& frame);
    bool handle_close_locked();
    bool handle_reset_locked();
    bool handle_xa_locked(const Frame& frame);
    bool handle_xc_locked(const Frame& frame);

    bool emit_frame_locked(const Frame& frame);
    bool emit_error_locked(RejectCode code, const char* message);
    bool reject_locked(RejectCode code, const char* message);
    bool fail_locked(RejectCode code, const char* message);
    bool emit_state_locked(LinkState state);
    void close_backend_locked();
    void start_backend_locked();

    // Backend callbacks (may run on backend threads; serialized by the recursive mutex).
    void on_backend_connection_state(BackendConnectionState state);
    void on_backend_local_description(bool is_offer, const std::string& sdp);
    void on_backend_local_candidate(const IceCandidate& candidate);
    void on_backend_local_candidates_end();
    void on_backend_channel_state(bool is_binary, bool open);
    void on_backend_xa_message(std::vector<uint8_t> bytes);
    void on_backend_xc_message(std::string text);

    void log_redacted(const std::string& message) const;

    mutable std::recursive_mutex mu_;
    std::unique_ptr<RtcBackend> backend_;
    SendFrameFn send_;
    LogFn log_;

    Limits limits_ = kHardLimits;
    bool hello_done_ = false;
    bool stop_ = false;
    bool closed_ = false;
    bool backend_started_ = false;
    bool suppress_backend_ = false;
    RtcRole role_ = RtcRole::Offerer;
    std::string nonce_;
    std::vector<std::string> features_;
    Phase phase_ = Phase::ExpectHello;
    bool xa_open_ = false;
    bool xc_open_ = false;
    bool local_sdp_sent_ = false;
    bool remote_answer_applied_ = false;
    bool has_state_ = false;
    LinkState last_state_ = LinkState::New;
    bool buffered_reported_ = false;
    uint64_t last_buffered_reported_ = 0;
    uint32_t resets_ = 0;
};

// Factory for backends (implemented by fake_backend.cpp / unavailable_backend.cpp / libdatachannel_backend.cpp).
std::unique_ptr<RtcBackend> make_fake_backend();
std::unique_ptr<RtcBackend> make_unavailable_backend();
#if defined(XMUSIC_HAVE_LIBDATACHANNEL)
std::unique_ptr<RtcBackend> make_libdatachannel_backend();
#endif

}  // namespace xrtc
