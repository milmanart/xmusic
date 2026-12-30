#include "worker_core.h"

#include <algorithm>
#include <utility>

#include "ice_policy.h"

namespace xrtc {
namespace {

constexpr uint32_t kMaxResets = 4;

bool has_feature(const std::vector<std::string>& list, const std::string& name) {
    return std::find(list.begin(), list.end(), name) != list.end();
}

Frame make_rejected(uint16_t code, const char* message) {
    Frame f;
    f.type = FrameType::Rejected;
    f.code = code;
    f.message = message;
    return f;
}

Frame make_error(uint16_t code, const char* message) {
    Frame f;
    f.type = FrameType::Error;
    f.code = code;
    f.message = message;
    return f;
}

}  // namespace

WorkerCore::WorkerCore(std::unique_ptr<RtcBackend> backend, SendFrameFn send, LogFn log)
    : backend_(std::move(backend)), send_(std::move(send)), log_(std::move(log)) {}

WorkerCore::~WorkerCore() { shutdown(); }

void WorkerCore::log_redacted(const std::string& message) const {
    if (log_) log_(message);
}

bool WorkerCore::emit_frame_locked(const Frame& frame) {
    if (!send_) {
        stop_ = true;
        return false;
    }
    std::vector<uint8_t> body;
    const Limits lim = hello_done_ ? limits_ : kHardLimits;
    std::string err;
    if (!encode_frame(frame, lim, body, &err)) {
        log_redacted("rtc worker encode failed: " + err);
        stop_ = true;
        return false;
    }
    if (!send_(body)) {
        log_redacted("rtc worker output rejected");
        stop_ = true;
        return false;
    }
    return true;
}

bool WorkerCore::reject_locked(RejectCode code, const char* message) {
    log_redacted("rtc worker rejected code=" + reject_code_name(static_cast<uint16_t>(code)));
    emit_frame_locked(make_rejected(static_cast<uint16_t>(code), message));
    stop_ = true;
    return false;
}

bool WorkerCore::fail_locked(RejectCode code, const char* message) {
    log_redacted("rtc worker error code=" + reject_code_name(static_cast<uint16_t>(code)));
    if (hello_done_) {
        emit_frame_locked(make_error(static_cast<uint16_t>(code), message));
    } else {
        emit_frame_locked(make_rejected(static_cast<uint16_t>(code), message));
    }
    phase_ = Phase::Terminal;
    stop_ = true;
    close_backend_locked();
    return false;
}

bool WorkerCore::emit_error_locked(RejectCode code, const char* message) {
    return fail_locked(code, message);
}

bool WorkerCore::emit_state_locked(LinkState state) {
    if (has_state_ && last_state_ == state) return true;
    Frame f;
    f.type = FrameType::State;
    f.state = state;
    if (!emit_frame_locked(f)) return false;
    has_state_ = true;
    last_state_ = state;
    return true;
}

void WorkerCore::close_backend_locked() {
    suppress_backend_ = true;
    if (!backend_started_) return;
    backend_started_ = false;
    if (backend_) backend_->close();
}

void WorkerCore::start_backend_locked() {
    if (!backend_) return;
    RtcBackendCallbacks cb;
    cb.on_connection_state = [this](BackendConnectionState s) { on_backend_connection_state(s); };
    cb.on_local_description = [this](bool is_offer, const std::string& sdp) {
        on_backend_local_description(is_offer, sdp);
    };
    cb.on_local_candidate = [this](const IceCandidate& c) { on_backend_local_candidate(c); };
    cb.on_local_candidates_end = [this]() { on_backend_local_candidates_end(); };
    cb.on_data_channel_state = [this](bool is_binary, bool open) { on_backend_channel_state(is_binary, open); };
    cb.on_xa_message = [this](std::vector<uint8_t> bytes) { on_backend_xa_message(std::move(bytes)); };
    cb.on_xc_message = [this](std::string text) { on_backend_xc_message(std::move(text)); };
    suppress_backend_ = false;
    backend_started_ = backend_->start(role_, cb);
}

bool WorkerCore::handle_hello_locked(const Frame& frame) {
    const Hello& h = frame.hello;
    if (h.major != kProtocolMajor) return reject_locked(RejectCode::UnsupportedMajor, "unsupported protocol major");
    if (h.minor < 1) return reject_locked(RejectCode::InvalidHello, "unsupported protocol minor");
    if (h.role != RtcRole::Offerer && h.role != RtcRole::Answerer) {
        return reject_locked(RejectCode::RoleUnsupported, "unsupported role");
    }
    std::string limit_err;
    if (!limits_request_valid(h.limits, &limit_err)) {
        return reject_locked(RejectCode::LimitInvalid, "invalid limits");
    }
    const Limits chosen = tighten_limits(h.limits);
    // Requirements for the accepted limits must also obey the hard caps.
    if (chosen.max_frame_bytes < kMinLimits.max_frame_bytes ||
        chosen.max_xa_frame_bytes < kMinLimits.max_xa_frame_bytes ||
        chosen.max_xc_bytes < kMinLimits.max_xc_bytes || chosen.max_sdp_bytes < kMinLimits.max_sdp_bytes ||
        chosen.max_xa_buffered_bytes < kMinLimits.max_xa_buffered_bytes) {
        return reject_locked(RejectCode::LimitInvalid, "limits below minimum");
    }
    static const std::vector<std::string> kSupported = {"rtc", "xa-binary", "xc-text", "lan-ice"};
    if (!has_feature(h.features, "rtc")) return reject_locked(RejectCode::FeatureMissing, "rtc feature required");
    for (const auto& f : h.features) {
        if (!has_feature(kSupported, f)) return reject_locked(RejectCode::FeatureMissing, "feature not supported");
    }
    if (!backend_ || !backend_->available()) {
        return reject_locked(RejectCode::BackendUnavailable, "rtc backend unavailable");
    }

    std::vector<std::string> negotiated_features;
    for (const auto& f : kSupported) {
        if (has_feature(h.features, f)) negotiated_features.push_back(f);
    }
    limits_ = chosen;
    role_ = h.role;
    nonce_ = h.nonce;
    features_ = negotiated_features;
    phase_ = Phase::Idle;
    hello_done_ = true;
    has_state_ = false;
    last_state_ = LinkState::New;
    buffered_reported_ = false;
    last_buffered_reported_ = 0;
    xa_open_ = false;
    xc_open_ = false;

    Frame accepted;
    accepted.type = FrameType::Accepted;
    accepted.accepted.major = kProtocolMajor;
    accepted.accepted.minor = static_cast<uint8_t>(std::min<uint32_t>(h.minor, kProtocolMinor));
    accepted.accepted.nonce = nonce_;
    accepted.accepted.features = features_;
    accepted.accepted.limits = limits_;
    if (!emit_frame_locked(accepted)) return false;
    log_redacted("rtc worker hello accepted role=" +
                 std::string(role_ == RtcRole::Offerer ? "offerer" : "answerer") +
                 " minor=" + std::to_string(accepted.accepted.minor));
    return true;
}

bool WorkerCore::handle_offer_locked() {
    if (role_ != RtcRole::Offerer) return fail_locked(RejectCode::ProtocolError, "offer for non-offerer");
    if (phase_ != Phase::Idle) return fail_locked(RejectCode::SessionState, "session already started");
    phase_ = Phase::Negotiating;
    xa_open_ = false;
    xc_open_ = false;
    local_sdp_sent_ = false;
    remote_answer_applied_ = false;
    buffered_reported_ = false;
    last_buffered_reported_ = 0;
    if (!emit_state_locked(LinkState::Connecting)) return false;
    start_backend_locked();
    if (!backend_started_) return fail_locked(RejectCode::Internal, "backend start failed");
    if (!backend_->create_offer()) return fail_locked(RejectCode::Internal, "offer creation failed");
    log_redacted("rtc worker offer requested");
    return !stop_;
}

bool WorkerCore::handle_accept_offer_locked(const Frame& frame) {
    if (role_ != RtcRole::Answerer) return fail_locked(RejectCode::ProtocolError, "accept for non-answerer");
    if (phase_ != Phase::Idle) return fail_locked(RejectCode::SessionState, "session already started");
    const std::string filtered = lan_only_sdp(frame.sdp, nullptr);
    if (filtered.size() > limits_.max_sdp_bytes) return fail_locked(RejectCode::Malformed, "offer sdp too large");
    phase_ = Phase::Negotiating;
    xa_open_ = false;
    xc_open_ = false;
    local_sdp_sent_ = false;
    remote_answer_applied_ = false;
    if (!emit_state_locked(LinkState::Connecting)) return false;
    start_backend_locked();
    if (!backend_started_) return fail_locked(RejectCode::Internal, "backend start failed");
    if (!backend_->accept_offer(filtered)) return fail_locked(RejectCode::Internal, "accept failed");
    log_redacted("rtc worker accept requested sdp_bytes=" + std::to_string(filtered.size()));
    return !stop_;
}

bool WorkerCore::handle_apply_answer_locked(const Frame& frame) {
    if (role_ != RtcRole::Offerer) return fail_locked(RejectCode::ProtocolError, "answer for non-offerer");
    if (phase_ != Phase::Offered || remote_answer_applied_) {
        return fail_locked(RejectCode::SessionState, "unexpected answer");
    }
    const std::string filtered = lan_only_sdp(frame.sdp, nullptr);
    if (filtered.size() > limits_.max_sdp_bytes) return fail_locked(RejectCode::Malformed, "answer sdp too large");
    if (!backend_started_ || !backend_->apply_answer(filtered)) {
        return fail_locked(RejectCode::Internal, "apply answer failed");
    }
    remote_answer_applied_ = true;
    log_redacted("rtc worker answer applied sdp_bytes=" + std::to_string(filtered.size()));
    return !stop_;
}

bool WorkerCore::handle_add_remote_ice_locked(const Frame& frame) {
    if (closed_ || stop_ || phase_ == Phase::Terminal || phase_ == Phase::ExpectHello) return !stop_;
    const IceCandidate& c = frame.ice;
    if (c.candidate.empty()) return true;
    if (c.candidate.size() > kMaxCandidateBytes) return fail_locked(RejectCode::Malformed, "candidate too large");
    if (!is_host_candidate(c.candidate, nullptr)) {
        log_redacted("rtc worker remote candidate dropped");
        return true;
    }
    if (!backend_started_ || !backend_) return true;
    // Like the Android link, a backend rejection of a single candidate is not fatal.
    backend_->add_remote_candidate(c);
    log_redacted("rtc worker remote candidate accepted");
    return !stop_;
}

bool WorkerCore::handle_close_locked() {
    log_redacted("rtc worker close requested");
    close_backend_locked();
    if (!(has_state_ && last_state_ == LinkState::Closed)) {
        emit_state_locked(LinkState::Closed);
    }
    phase_ = Phase::Terminal;
    closed_ = true;
    stop_ = true;
    return false;
}

bool WorkerCore::handle_reset_locked() {
    if (resets_ >= kMaxResets) return fail_locked(RejectCode::RateLimited, "reset limit reached");
    ++resets_;
    close_backend_locked();
    suppress_backend_ = false;
    xa_open_ = false;
    xc_open_ = false;
    local_sdp_sent_ = false;
    remote_answer_applied_ = false;
    buffered_reported_ = false;
    last_buffered_reported_ = 0;
    phase_ = Phase::Idle;
    has_state_ = false;
    last_state_ = LinkState::New;
    if (!emit_state_locked(LinkState::New)) return false;
    log_redacted("rtc worker session reset index=" + std::to_string(resets_));
    return true;
}

bool WorkerCore::handle_xa_locked(const Frame& frame) {
    if (phase_ != Phase::Open) return fail_locked(RejectCode::SessionState, "xa before open");
    const uint64_t len = frame.bytes.size();
    if (len == 0 || len > limits_.max_xa_frame_bytes) return fail_locked(RejectCode::Malformed, "xa size invalid");
    const uint64_t buffered = backend_ ? backend_->xa_buffered() : 0;
    const bool fits = len <= limits_.max_xa_buffered_bytes && buffered <= limits_.max_xa_buffered_bytes - len;
    Frame result;
    result.type = FrameType::XaResult;
    if (!fits) {
        uint64_t report = std::min<uint64_t>(buffered, kMaxBufferedReport);
        result.flag = false;
        result.buffered = report;
        if (!emit_frame_locked(result)) return false;
        buffered_reported_ = true;
        last_buffered_reported_ = report;
        log_redacted("rtc worker xa rejected backpressure bytes=" + std::to_string(len));
        return true;
    }
    const bool ok = backend_ && backend_->send_xa(frame.bytes);
    uint64_t after = backend_ ? backend_->xa_buffered() : 0;
    after = std::min<uint64_t>(after, kMaxBufferedReport);
    result.flag = ok;
    result.buffered = after;
    if (!emit_frame_locked(result)) return false;
    buffered_reported_ = true;
    last_buffered_reported_ = after;
    if (!ok) log_redacted("rtc worker xa send rejected bytes=" + std::to_string(len));
    return true;
}

bool WorkerCore::handle_xc_locked(const Frame& frame) {
    if (phase_ != Phase::Open) return fail_locked(RejectCode::SessionState, "xc before open");
    if (frame.text.size() > limits_.max_xc_bytes) return fail_locked(RejectCode::Malformed, "xc too large");
    if (!backend_ || !backend_->send_xc(frame.text)) {
        return fail_locked(RejectCode::Backpressure, "xc send rejected");
    }
    log_redacted("rtc worker xc sent bytes=" + std::to_string(frame.text.size()));
    return !stop_;
}

bool WorkerCore::handle_frame_locked(const std::vector<uint8_t>& body) {
    if (stop_) return false;
    Frame frame;
    std::string err;
    const Limits lim = hello_done_ ? limits_ : kHardLimits;
    if (!decode_frame(body.data(), body.size(), lim, frame, &err)) {
        return fail_locked(RejectCode::Malformed, "malformed frame");
    }
    if (!hello_done_) {
        if (frame.type != FrameType::Hello) return fail_locked(RejectCode::ProtocolError, "hello required");
        return handle_hello_locked(frame);
    }
    switch (frame.type) {
        case FrameType::Hello:
            return fail_locked(RejectCode::ProtocolError, "duplicate hello");
        case FrameType::Offer:
            return handle_offer_locked();
        case FrameType::AcceptOffer:
            return handle_accept_offer_locked(frame);
        case FrameType::ApplyAnswer:
            return handle_apply_answer_locked(frame);
        case FrameType::AddRemoteIce:
            return handle_add_remote_ice_locked(frame);
        case FrameType::Close:
            return handle_close_locked();
        case FrameType::Reset:
            return handle_reset_locked();
        case FrameType::XaData:
            return handle_xa_locked(frame);
        case FrameType::XcText:
            return handle_xc_locked(frame);
        default:
            return fail_locked(RejectCode::ProtocolError, "unexpected frame");
    }
}

bool WorkerCore::handle_frame(const std::vector<uint8_t>& body) {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    return handle_frame_locked(body);
}

void WorkerCore::handle_bad_frame() {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (stop_) return;
    if (hello_done_) {
        fail_locked(RejectCode::Malformed, "invalid frame length");
    } else {
        reject_locked(RejectCode::Malformed, "invalid frame length");
    }
}

void WorkerCore::on_transport_closed() {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (!closed_) {
        closed_ = true;
        stop_ = true;
        phase_ = Phase::Terminal;
        log_redacted("rtc worker transport closed");
    }
    close_backend_locked();
}

void WorkerCore::poll() {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (!hello_done_ || !backend_started_ || phase_ != Phase::Open || stop_ || closed_ || suppress_backend_ ||
        !backend_) {
        return;
    }
    uint64_t buffered = std::min<uint64_t>(backend_->xa_buffered(), kMaxBufferedReport);
    if (!buffered_reported_ || buffered != last_buffered_reported_) {
        Frame f;
        f.type = FrameType::XaBuffered;
        f.buffered = buffered;
        if (emit_frame_locked(f)) {
            buffered_reported_ = true;
            last_buffered_reported_ = buffered;
        }
    }
}

void WorkerCore::shutdown() {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (phase_ != Phase::Terminal) phase_ = Phase::Terminal;
    closed_ = true;
    stop_ = true;
    close_backend_locked();
}

bool WorkerCore::should_stop() const {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    return stop_;
}

bool WorkerCore::hello_done() const {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    return hello_done_;
}

LinkState WorkerCore::state() const {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    return has_state_ ? last_state_ : LinkState::New;
}

Limits WorkerCore::limits() const {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    return limits_;
}

uint32_t WorkerCore::reset_count() const {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    return resets_;
}

void WorkerCore::on_backend_connection_state(BackendConnectionState state) {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (suppress_backend_ || stop_ || closed_ || phase_ == Phase::ExpectHello) return;
    switch (state) {
        case BackendConnectionState::Connecting:
            if (phase_ != Phase::Terminal) emit_state_locked(LinkState::Connecting);
            break;
        case BackendConnectionState::Connected:
            break;
        case BackendConnectionState::Failed:
            log_redacted("rtc worker backend failed");
            if (phase_ != Phase::Terminal) {
                emit_state_locked(LinkState::Failed);
                phase_ = Phase::Terminal;
            }
            stop_ = true;
            close_backend_locked();
            break;
        case BackendConnectionState::Closed:
            log_redacted("rtc worker backend closed");
            if (phase_ != Phase::Terminal) {
                emit_state_locked(LinkState::Closed);
                phase_ = Phase::Terminal;
            }
            stop_ = true;
            close_backend_locked();
            break;
    }
}

void WorkerCore::on_backend_local_description(bool is_offer, const std::string& sdp) {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (suppress_backend_ || stop_ || closed_ || phase_ == Phase::Terminal || !hello_done_) return;
    const std::string filtered = lan_only_sdp(sdp, nullptr);
    if (filtered.size() > limits_.max_sdp_bytes) {
        fail_locked(RejectCode::Malformed, "local sdp too large");
        return;
    }
    if (role_ == RtcRole::Offerer) {
        if (!is_offer || phase_ != Phase::Negotiating || local_sdp_sent_) {
            fail_locked(RejectCode::Internal, "unexpected local description");
            return;
        }
        Frame f;
        f.type = FrameType::SdpOffer;
        f.sdp = filtered;
        if (!emit_frame_locked(f)) return;
        local_sdp_sent_ = true;
        phase_ = Phase::Offered;
        log_redacted("rtc worker local offer sdp_bytes=" + std::to_string(filtered.size()));
        return;
    }
    if (is_offer || phase_ != Phase::Negotiating || local_sdp_sent_) {
        fail_locked(RejectCode::Internal, "unexpected local description");
        return;
    }
    Frame f;
    f.type = FrameType::SdpAnswer;
    f.sdp = filtered;
    if (!emit_frame_locked(f)) return;
    local_sdp_sent_ = true;
    phase_ = Phase::AnswerCreated;
    log_redacted("rtc worker local answer sdp_bytes=" + std::to_string(filtered.size()));
}

void WorkerCore::on_backend_local_candidate(const IceCandidate& candidate) {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (suppress_backend_ || stop_ || closed_ || phase_ == Phase::Terminal) return;
    if (candidate.candidate.empty() || candidate.candidate.size() > kMaxCandidateBytes ||
        candidate.mid.size() > kMaxMidBytes || !valid_utf8(candidate.candidate) ||
        (candidate.has_mid && !valid_utf8(candidate.mid)) ||
        candidate.mline_index < 0 || candidate.mline_index > kMaxMlineIndex) {
        log_redacted("rtc worker local candidate dropped malformed");
        return;
    }
    if (!is_host_candidate(candidate.candidate, nullptr)) {
        log_redacted("rtc worker local candidate dropped non-lan");
        return;
    }
    Frame f;
    f.type = FrameType::LocalIce;
    f.ice = candidate;
    if (!emit_frame_locked(f)) return;
    log_redacted("rtc worker local candidate emitted");
}

void WorkerCore::on_backend_local_candidates_end() {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (suppress_backend_ || stop_ || closed_ || phase_ == Phase::Terminal) return;
    Frame f;
    f.type = FrameType::LocalIceEnd;
    emit_frame_locked(f);
}

void WorkerCore::on_backend_channel_state(bool is_binary, bool open) {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (suppress_backend_ || stop_ || closed_ || phase_ == Phase::ExpectHello) return;
    if (open) {
        if (is_binary) xa_open_ = true;
        else xc_open_ = true;
        if (xa_open_ && xc_open_ && phase_ != Phase::Open) {
            phase_ = Phase::Open;
            if (emit_state_locked(LinkState::Open)) log_redacted("rtc worker channels open");
        }
        return;
    }
    if (is_binary) xa_open_ = false;
    else xc_open_ = false;
    if (phase_ == Phase::Terminal || phase_ == Phase::Idle) return;
    log_redacted("rtc worker channel closed");
    emit_state_locked(LinkState::Failed);
    phase_ = Phase::Terminal;
    stop_ = true;
    close_backend_locked();
}

void WorkerCore::on_backend_xa_message(std::vector<uint8_t> bytes) {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (suppress_backend_ || stop_ || closed_ || phase_ == Phase::Terminal) return;
    if (phase_ != Phase::Open) {
        fail_locked(RejectCode::ProtocolError, "backend xa before open");
        return;
    }
    if (bytes.empty() || bytes.size() > limits_.max_xa_frame_bytes) {
        fail_locked(RejectCode::Malformed, "backend xa size invalid");
        return;
    }
    Frame f;
    f.type = FrameType::XaData;
    f.bytes = std::move(bytes);
    emit_frame_locked(f);
}

void WorkerCore::on_backend_xc_message(std::string text) {
    std::lock_guard<std::recursive_mutex> lock(mu_);
    if (suppress_backend_ || stop_ || closed_ || phase_ == Phase::Terminal) return;
    if (phase_ != Phase::Open) {
        fail_locked(RejectCode::ProtocolError, "backend xc before open");
        return;
    }
    if (text.size() > limits_.max_xc_bytes || text.find('\0') != std::string::npos || !valid_utf8(text)) {
        fail_locked(RejectCode::Malformed, "backend xc invalid");
        return;
    }
    Frame f;
    f.type = FrameType::XcText;
    f.text = std::move(text);
    emit_frame_locked(f);
}

}  // namespace xrtc
