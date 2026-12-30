// Honest backend used when the worker was built without libdatachannel (or the test fake). The worker still
// speaks the bounded protocol and rejects the handshake with BACKEND_UNAVAILABLE instead of pretending to connect.
#include "rtc_backend.h"
#include "worker_core.h"

namespace xrtc {
namespace {

class UnavailableBackend : public RtcBackend {
public:
    bool available() override { return false; }
    bool start(RtcRole, const RtcBackendCallbacks&) override { return false; }
    bool create_offer() override { return false; }
    bool accept_offer(const std::string&) override { return false; }
    bool apply_answer(const std::string&) override { return false; }
    bool add_remote_candidate(const IceCandidate&) override { return false; }
    bool send_xa(const std::vector<uint8_t>&) override { return false; }
    bool send_xc(const std::string&) override { return false; }
    uint64_t xa_buffered() const override { return 0; }
    void close() override {}
};

}  // namespace

std::unique_ptr<RtcBackend> make_unavailable_backend() { return std::make_unique<UnavailableBackend>(); }

}  // namespace xrtc
