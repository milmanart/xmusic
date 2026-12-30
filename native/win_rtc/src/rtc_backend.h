// Narrow backend boundary between the transport worker protocol and a WebRTC implementation.
// The portable worker core owns all framing, validation, LAN-only ICE policy, state aggregation and caps; a backend
// owns only libdatachannel/libwebrtc objects (or the portable fake used by tests). No raw pointers cross the worker
// protocol and no SDP/candidate/audio data is ever logged.
#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

#include "protocol.h"

namespace xrtc {

enum class BackendConnectionState {
    Connecting,
    Connected,
    Failed,
    Closed,
};

struct RtcBackendCallbacks {
    std::function<void(BackendConnectionState)> on_connection_state;
    // is_offer=true for an outgoing offer SDP, false for an answer SDP.
    std::function<void(bool is_offer, const std::string& sdp)> on_local_description;
    std::function<void(const IceCandidate&)> on_local_candidate;
    std::function<void()> on_local_candidates_end;
    // is_binary=true for `xa`, false for `xc`.
    std::function<void(bool is_binary, bool open)> on_data_channel_state;
    std::function<void(std::vector<uint8_t>)> on_xa_message;
    std::function<void(std::string)> on_xc_message;
};

class RtcBackend {
public:
    virtual ~RtcBackend() = default;

    // False when this build has no usable WebRTC implementation (handshake is rejected honestly).
    virtual bool available() = 0;

    // Creates the peer connection and binds the callbacks. Must not emit local descriptions before create_offer or
    // accept_offer is called. No ICE servers are ever configured (LAN-only host candidates).
    virtual bool start(RtcRole role, const RtcBackendCallbacks& callbacks) = 0;

    // Offerer: creates the `xa`/`xc` data channels, generates the offer and starts ICE gathering.
    virtual bool create_offer() = 0;

    // Answerer: applies the (already LAN-filtered) remote offer, creates the answer and starts gathering.
    virtual bool accept_offer(const std::string& sdp) = 0;

    // Offerer: applies the (already LAN-filtered) remote answer.
    virtual bool apply_answer(const std::string& sdp) = 0;

    virtual bool add_remote_candidate(const IceCandidate& candidate) = 0;

    // Returns false when the channel is not open or the bounded send buffer would exceed the 1 MiB cap.
    virtual bool send_xa(const std::vector<uint8_t>& bytes) = 0;
    virtual bool send_xc(const std::string& text) = 0;

    virtual uint64_t xa_buffered() const = 0;

    // Closes the peer connection/data channels and stops backend threads/callbacks before returning. Idempotent.
    virtual void close() = 0;
};

}  // namespace xrtc
