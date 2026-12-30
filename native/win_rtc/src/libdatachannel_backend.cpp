// Optional libdatachannel backend (compiled only with XMUSIC_WIN_RTC_USE_LIBDATACHANNEL=ON and
// XMUSIC_HAVE_LIBDATACHANNEL). No dependency is vendored or downloaded; CMake must find an approved
// libdatachannel installation. This file has not been compiled in the portable (no-dependency) build.
#include "protocol.h"

#if defined(XMUSIC_HAVE_LIBDATACHANNEL)

#include "rtc_backend.h"
#include "worker_core.h"

#include <rtc/rtc.hpp>

#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <utility>
#include <variant>
#include <vector>

namespace xrtc {
namespace {

class LibDataChannelBackend : public RtcBackend {
public:
    ~LibDataChannelBackend() override { close(); }

    bool available() override { return true; }

    bool start(RtcRole role, const RtcBackendCallbacks& callbacks) override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        close_locked();
        role_ = role;
        callbacks_ = callbacks;
        closing_ = false;
        started_ = true;
        try {
            // No ICE servers: LAN-only host candidates only, matching IceFilter.
            rtc::Configuration config;
            pc_ = std::make_shared<rtc::PeerConnection>(config);
            pc_->onStateChange([this](rtc::PeerConnection::State state) {
                BackendConnectionState mapped = BackendConnectionState::Connecting;
                switch (state) {
                    case rtc::PeerConnection::State::New:
                    case rtc::PeerConnection::State::Connecting:
                        mapped = BackendConnectionState::Connecting;
                        break;
                    case rtc::PeerConnection::State::Connected:
                        mapped = BackendConnectionState::Connected;
                        break;
                    case rtc::PeerConnection::State::Disconnected:
                    case rtc::PeerConnection::State::Failed:
                        mapped = BackendConnectionState::Failed;
                        break;
                    case rtc::PeerConnection::State::Closed:
                        mapped = BackendConnectionState::Closed;
                        break;
                }
                auto cb = copy_connection_cb();
                if (cb) cb(mapped);
            });
            pc_->onGatheringStateChange([this](rtc::PeerConnection::GatheringState state) {
                if (state != rtc::PeerConnection::GatheringState::Complete) return;
                auto cb = copy_candidates_end_cb();
                if (cb) cb();
            });
            pc_->onLocalDescription([this](rtc::Description description) {
                const bool is_offer = description.type() == rtc::Description::Type::Offer;
                const std::string sdp = static_cast<std::string>(description);
                auto cb = copy_description_cb();
                if (cb) cb(is_offer, sdp);
            });
            pc_->onLocalCandidate([this](rtc::Candidate candidate) {
                IceCandidate c;
                c.candidate = candidate.candidate();
                c.has_mid = true;
                c.mid = candidate.mid();
                c.mline_index = 0;
                auto cb = copy_candidate_cb();
                if (cb) cb(c);
            });
            pc_->onDataChannel([this](std::shared_ptr<rtc::DataChannel> dc) {
                handle_remote_channel(std::move(dc));
            });
            return true;
        } catch (...) {
            close_locked();
            return false;
        }
    }

    bool create_offer() override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!started_ || !pc_) return false;
        try {
            // Channels must exist before the offer so the remote peer accepts them.
            if (!make_channel_locked(true)) return false;
            if (!make_channel_locked(false)) return false;
            pc_->setLocalDescription(rtc::Description::Type::Offer);
            return true;
        } catch (...) {
            return false;
        }
    }

    bool accept_offer(const std::string& sdp) override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!started_ || !pc_) return false;
        try {
            pc_->setRemoteDescription(rtc::Description(sdp, rtc::Description::Type::Offer));
            pc_->setLocalDescription(rtc::Description::Type::Answer);
            return true;
        } catch (...) {
            return false;
        }
    }

    bool apply_answer(const std::string& sdp) override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!started_ || !pc_) return false;
        try {
            pc_->setRemoteDescription(rtc::Description(sdp, rtc::Description::Type::Answer));
            return true;
        } catch (...) {
            return false;
        }
    }

    bool add_remote_candidate(const IceCandidate& candidate) override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!started_ || !pc_ || candidate.candidate.empty()) return false;
        try {
            pc_->addRemoteCandidate(rtc::Candidate(candidate.candidate, candidate.has_mid ? candidate.mid : "0"));
            return true;
        } catch (...) {
            return false;
        }
    }

    bool send_xa(const std::vector<uint8_t>& bytes) override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!started_ || !xa_ || !xa_->isOpen()) return false;
        try {
            rtc::binary payload(bytes.size());
            if (!bytes.empty()) std::memcpy(payload.data(), bytes.data(), bytes.size());
            if (!xa_->send(payload)) return false;
            return true;
        } catch (...) {
            return false;
        }
    }

    bool send_xc(const std::string& text) override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!started_ || !xc_ || !xc_->isOpen()) return false;
        try {
            return xc_->send(text);
        } catch (...) {
            return false;
        }
    }

    uint64_t xa_buffered() const override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        try {
            return xa_ ? static_cast<uint64_t>(xa_->bufferedAmount()) : 0;
        } catch (...) {
            return 0;
        }
    }

    void close() override {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        close_locked();
    }

private:
    void close_locked() {
        closing_ = true;
        started_ = false;
        try {
            if (xa_) xa_->close();
        } catch (...) {
        }
        try {
            if (xc_) xc_->close();
        } catch (...) {
        }
        xa_.reset();
        xc_.reset();
        try {
            if (pc_) pc_->close();
        } catch (...) {
        }
        pc_.reset();
        callbacks_ = RtcBackendCallbacks{};
    }

    void bind_channel(const std::shared_ptr<rtc::DataChannel>& dc, bool binary) {
        dc->onOpen([this, binary]() {
            auto cb = copy_channel_state_cb();
            if (cb) cb(binary, true);
        });
        dc->onClosed([this, binary]() {
            auto cb = copy_channel_state_cb();
            if (cb) cb(binary, false);
        });
        dc->onError([this](const std::string&) {
            auto cb = copy_connection_cb();
            if (cb) cb(BackendConnectionState::Failed);
        });
        dc->onMessage([this, binary](rtc::message_variant message) {
            if (closing_) return;
            if (auto* str = std::get_if<std::string>(&message)) {
                if (!binary) {
                    auto cb = copy_xc_cb();
                    if (cb) cb(*str);
                }
                return;
            }
            if (auto* data = std::get_if<rtc::binary>(&message)) {
                if (!binary) return;
                std::vector<uint8_t> bytes(data->size());
                if (!data->empty()) std::memcpy(bytes.data(), data->data(), data->size());
                auto cb = copy_xa_cb();
                if (cb) cb(std::move(bytes));
            }
        });
    }

    void handle_remote_channel(std::shared_ptr<rtc::DataChannel> dc) {
        if (!dc) return;
        const std::string label = dc->label();
        if (label != "xa" && label != "xc") {
            try {
                dc->close();
            } catch (...) {
            }
            return;
        }
        const bool binary = label == "xa";
        {
            std::lock_guard<std::recursive_mutex> lock(mu_);
            if (closing_ || !started_) {
                try {
                    dc->close();
                } catch (...) {
                }
                return;
            }
        }
        bind_channel(dc, binary);
        std::lock_guard<std::recursive_mutex> lock(mu_);
        if (!closing_) {
            if (binary) xa_ = std::move(dc);
            else xc_ = std::move(dc);
        }
    }

    bool make_channel_locked(bool binary) {
        const char* label = binary ? "xa" : "xc";
        auto dc = pc_->createDataChannel(label);
        if (!dc) return false;
        bind_channel(dc, binary);
        if (binary) xa_ = dc;
        else xc_ = dc;
        return true;
    }

    std::function<void(BackendConnectionState)> copy_connection_cb() {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        return callbacks_.on_connection_state;
    }
    std::function<void(bool, const std::string&)> copy_description_cb() {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        return callbacks_.on_local_description;
    }
    std::function<void(const IceCandidate&)> copy_candidate_cb() {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        return callbacks_.on_local_candidate;
    }
    std::function<void()> copy_candidates_end_cb() {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        return callbacks_.on_local_candidates_end;
    }
    std::function<void(bool, bool)> copy_channel_state_cb() {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        return callbacks_.on_data_channel_state;
    }
    std::function<void(std::vector<uint8_t>)> copy_xa_cb() {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        return callbacks_.on_xa_message;
    }
    std::function<void(std::string)> copy_xc_cb() {
        std::lock_guard<std::recursive_mutex> lock(mu_);
        return callbacks_.on_xc_message;
    }

    mutable std::recursive_mutex mu_;
    std::shared_ptr<rtc::PeerConnection> pc_;
    std::shared_ptr<rtc::DataChannel> xa_;
    std::shared_ptr<rtc::DataChannel> xc_;
    RtcBackendCallbacks callbacks_;
    RtcRole role_ = RtcRole::Offerer;
    bool started_ = false;
    bool closing_ = false;
};

}  // namespace

std::unique_ptr<RtcBackend> make_libdatachannel_backend() { return std::make_unique<LibDataChannelBackend>(); }

}  // namespace xrtc

#endif  // XMUSIC_HAVE_LIBDATACHANNEL
