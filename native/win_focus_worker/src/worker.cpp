#include "focus_worker/worker.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <fstream>
#include <limits>

#include "focus_worker/sha256.h"

namespace focus_worker {

namespace {

int64_t steady_now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

bool require_only(const JsonValue& obj, const std::vector<const char*>& allowed, std::string* error) {
    if (!obj.is_object()) {
        if (error) *error = "expected JSON object";
        return false;
    }
    for (const auto& entry : obj.object_value) {
        bool found = false;
        for (const char* key : allowed) {
            if (entry.first == key) {
                found = true;
                break;
            }
        }
        if (!found) {
            if (error) *error = "unknown field";
            return false;
        }
    }
    return true;
}

bool require_string(const JsonValue& obj, const char* key, std::string& out, size_t max_len, bool allow_empty,
                    std::string* error) {
    const JsonValue* value = obj.find(key);
    if (!value || !value->is_string()) {
        if (error) *error = std::string("missing or invalid field '") + key + "'";
        return false;
    }
    if (!allow_empty && value->string_value.empty()) {
        if (error) *error = std::string("empty field '") + key + "'";
        return false;
    }
    if (value->string_value.size() > max_len) {
        if (error) *error = std::string("field '") + key + "' is too long";
        return false;
    }
    for (unsigned char c : value->string_value) {
        if (c < 0x20 || c == 0x7f) {
            if (error) *error = std::string("field '") + key + "' has control characters";
            return false;
        }
    }
    out = value->string_value;
    return true;
}

bool require_int(const JsonValue& obj, const char* key, int64_t min, int64_t max, int64_t& out, std::string* error) {
    const JsonValue* value = obj.find(key);
    if (!value || !value->is_int()) {
        if (error) *error = std::string("missing or invalid integer field '") + key + "'";
        return false;
    }
    if (value->int_value < min || value->int_value > max) {
        if (error) *error = std::string("field '") + key + "' is out of range";
        return false;
    }
    out = value->int_value;
    return true;
}

bool parse_dims(const JsonValue& obj, const char* key, const Limits& limits, std::vector<int32_t>& out,
                std::string* error) {
    const JsonValue* value = obj.find(key);
    if (!value || !value->is_array()) {
        if (error) *error = "expected dims array";
        return false;
    }
    if (value->array_value.empty() || value->array_value.size() > 4) {
        if (error) *error = "invalid tensor rank";
        return false;
    }
    out.clear();
    for (const auto& item : value->array_value) {
        if (!item.is_int() || item.int_value <= 0 || item.int_value > 1000000) {
            if (error) *error = "invalid tensor dimension";
            return false;
        }
        out.push_back(static_cast<int32_t>(item.int_value));
    }
    if (!tensor_byte_count(out, limits.max_tensor_bytes, nullptr)) {
        if (error) *error = "tensor exceeds byte limit or overflows";
        return false;
    }
    return true;
}

std::string control_type(const JsonValue& control) {
    const JsonValue* type = control.find("type");
    if (!type || !type->is_string()) return "";
    return type->string_value;
}

std::string feature_version(const std::string& version) {
    std::string out;
    for (char c : version) {
        char lower = c;
        if (c >= 'A' && c <= 'Z') lower = static_cast<char>(c - 'A' + 'a');
        if ((lower >= 'a' && lower <= 'z') || (lower >= '0' && lower <= '9') || lower == '.' || lower == '_' ||
            lower == '-') {
            out.push_back(lower);
        }
        if (out.size() >= 20) break;
    }
    while (!out.empty() && !((out.back() >= 'a' && out.back() <= 'z') || (out.back() >= '0' && out.back() <= '9'))) {
        out.pop_back();
    }
    return out;
}

std::vector<float> decode_float_le(const std::vector<uint8_t>& data) {
    std::vector<float> out(data.size() / 4);
    for (size_t i = 0; i < out.size(); ++i) {
        const uint32_t bits = static_cast<uint32_t>(data[i * 4]) |
                              (static_cast<uint32_t>(data[i * 4 + 1]) << 8) |
                              (static_cast<uint32_t>(data[i * 4 + 2]) << 16) |
                              (static_cast<uint32_t>(data[i * 4 + 3]) << 24);
        float f = 0.0f;
        std::memcpy(&f, &bits, sizeof(f));
        out[i] = f;
    }
    return out;
}

std::vector<uint8_t> encode_float_le(const std::vector<float>& data) {
    std::vector<uint8_t> out(data.size() * 4);
    for (size_t i = 0; i < data.size(); ++i) {
        uint32_t bits = 0;
        std::memcpy(&bits, &data[i], sizeof(bits));
        out[i * 4] = static_cast<uint8_t>(bits & 0xff);
        out[i * 4 + 1] = static_cast<uint8_t>((bits >> 8) & 0xff);
        out[i * 4 + 2] = static_cast<uint8_t>((bits >> 16) & 0xff);
        out[i * 4 + 3] = static_cast<uint8_t>((bits >> 24) & 0xff);
    }
    return out;
}

std::string join_path(const std::string& dir, const std::string& leaf) {
    if (dir.empty()) return leaf;
    const char last = dir.back();
#ifdef _WIN32
    if (last == '/' || last == '\\') return dir + leaf;
    return dir + "\\" + leaf;
#else
    if (last == '/') return dir + leaf;
    return dir + "/" + leaf;
#endif
}

bool has_path_marker(const std::string& token) {
    if (token.find('/') != std::string::npos || token.find('\\') != std::string::npos) return true;
    if (token.size() >= 2 && token[1] == ':' &&
        ((token[0] >= 'A' && token[0] <= 'Z') || (token[0] >= 'a' && token[0] <= 'z'))) {
        return true;
    }
    if (token.find(".onnx") != std::string::npos) return true;
    return false;
}

}  // namespace

FocusWorkerCore::FocusWorkerCore(WorkerConfig config, std::unique_ptr<FocusRuntime> runtime, FrameSink* sink,
                                 LogSink* log)
    : config_(std::move(config)), runtime_(std::move(runtime)), sink_(sink), log_(log) {
    if (!config_.clock_ms) config_.clock_ms = steady_now_ms;
    hello_ = config_.hello;
    hello_.protocol_major = kProtocolMajor;
    hello_.minor = kProtocolMinor;
    hello_.role = "focus-separation";
    probe_ = runtime_ ? runtime_->probe() : RuntimeProbeResult();
    std::vector<std::string> supported = {"separate", "cancel", "progress", "placement"};
    if (probe_.ort_available) {
        supported.push_back("provider.cpu");
        if (probe_.dml_available) supported.push_back("provider.dml");
        const std::string version = feature_version(probe_.ort_version);
        if (!version.empty()) supported.push_back("runtime.ort." + version);
    }
    hello_.supported_features = supported;
    hello_.required_features = {"separate"};
    limits_ = hello_.limits;
    negotiated_limits_ = limits_;
    slot_used_.assign(static_cast<size_t>(limits_.max_slots), false);
    last_activity_ms_ = config_.clock_ms();
}

FocusWorkerCore::~FocusWorkerCore() {
    stop();
    join();
}

void FocusWorkerCore::start() {
    std::lock_guard<std::mutex> lock(state_mutex_);
    if (started_) return;
    started_ = true;
    last_activity_ms_ = config_.clock_ms();
    // Emit the Hello immediately; the host validates and replies with Accepted.
    std::vector<uint8_t> bytes;
    std::string error;
    if (encode_control_frame(hello_.to_json(), limits_, bytes, &error)) {
        std::lock_guard<std::mutex> out_lock(output_mutex_);
        if (sink_) sink_->write(bytes);
    }
    job_thread_ = std::thread(&FocusWorkerCore::job_thread_main, this);
}

bool FocusWorkerCore::stop_requested() const {
    std::lock_guard<std::mutex> lock(state_mutex_);
    return stopping_ || exiting_;
}

int FocusWorkerCore::exit_code() const {
    std::lock_guard<std::mutex> lock(state_mutex_);
    return exit_code_;
}

bool FocusWorkerCore::model_loaded() const {
    std::lock_guard<std::mutex> lock(state_mutex_);
    return model_loaded_;
}

bool FocusWorkerCore::handshake_completed() const {
    std::lock_guard<std::mutex> lock(limits_mutex_);
    return handshake_done_;
}

Limits FocusWorkerCore::negotiated_limits() const {
    std::lock_guard<std::mutex> lock(limits_mutex_);
    return negotiated_limits_;
}

bool FocusWorkerCore::valid_path_segment(const std::string& value, size_t max_len) {
    if (value.empty() || value.size() > max_len) return false;
    if (value == "." || value == "..") return false;
    const char first = value[0];
    if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z') || (first >= '0' && first <= '9'))) {
        return false;
    }
    for (char c : value) {
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '_' ||
            c == '-' || c == '+') {
            continue;
        }
        return false;
    }
    if (value.find("..") != std::string::npos) return false;
    return true;
}

std::string FocusWorkerCore::sanitize_message(const std::string& raw) {
    std::string out;
    std::string token;
    auto flush_token = [&]() {
        if (token.empty()) return;
        if (has_path_marker(token)) {
            out += "[redacted]";
        } else {
            out += token;
        }
        token.clear();
    };
    for (unsigned char c : raw) {
        if (c < 0x20 || c >= 0x7f) {
            token.push_back('?');
        } else if (c == ' ' || c == '\t') {
            flush_token();
            if (out.size() < 240) out.push_back(' ');
        } else {
            token.push_back(static_cast<char>(c));
        }
    }
    flush_token();
    while (!out.empty() && out.back() == ' ') out.pop_back();
    if (out.size() > 240) {
        out.resize(240);
        out += "...";
    }
    if (out.empty()) out = "error";
    return out;
}

void FocusWorkerCore::log_event(const std::string& event, const std::string& detail) {
    if (!log_) return;
    std::string line = "event=" + event;
    if (!detail.empty()) line += " detail=" + sanitize_message(detail);
    log_->log(line);
}

void FocusWorkerCore::emit_control(const JsonValue& control) {
    if (!sink_) return;
    std::vector<uint8_t> bytes;
    std::string error;
    Limits limits;
    {
        std::lock_guard<std::mutex> lock(limits_mutex_);
        limits = handshake_done_ ? negotiated_limits_ : limits_;
    }
    if (!encode_control_frame(control, limits, bytes, &error)) {
        log_event("control_encode_failed", error);
        return;
    }
    std::lock_guard<std::mutex> out_lock(output_mutex_);
    sink_->write(bytes);
}

void FocusWorkerCore::emit_error(bool has_request_id, int64_t request_id, const std::string& code,
                                 const std::string& message) {
    JsonValue control = make_error_control(has_request_id, request_id, code, sanitize_message(message));
    emit_control(control);
}

void FocusWorkerCore::fail_fatal(const std::string& code, const std::string& message) {
    {
        std::lock_guard<std::mutex> lock(state_mutex_);
        stopping_ = true;
        exiting_ = true;
        exit_code_ = 1;
    }
    emit_error(false, 0, code, message);
    job_cv_.notify_all();
    log_event("fatal", code);
}

bool FocusWorkerCore::handle_frame(const Frame& frame) {
    {
        std::lock_guard<std::mutex> lock(state_mutex_);
        last_activity_ms_ = config_.clock_ms();
    }
    if (handshaking_) {
        if (frame.is_tensor) {
            fail_fatal("protocol_error", "expected accepted handshake");
            return false;
        }
        if (control_type(frame.control) != "accepted") {
            fail_fatal("protocol_error", "expected accepted handshake");
            return false;
        }
        return handle_accepted(frame.control);
    }
    if (!frame.is_tensor) {
        return handle_control(frame.control);
    }
    return handle_tensor(frame.tensor);
}

bool FocusWorkerCore::handle_accepted(const JsonValue& control) {
    Accepted accepted;
    std::string error;
    if (!Accepted::from_json(control, accepted, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    const Hello& hello = hello_;
    if (accepted.chosen_minor < kMinSupportedMinor || accepted.chosen_minor > hello.minor) {
        fail_fatal("handshake_rejected", "chosen minor is outside supported range");
        return false;
    }
    for (const auto& feature : accepted.features) {
        if (std::find(hello.supported_features.begin(), hello.supported_features.end(), feature) ==
            hello.supported_features.end()) {
            fail_fatal("handshake_rejected", "accepted feature is not advertised");
            return false;
        }
    }
    for (const auto& required : hello.required_features) {
        if (std::find(accepted.features.begin(), accepted.features.end(), required) == accepted.features.end()) {
            fail_fatal("handshake_rejected", "required feature missing from accepted");
            return false;
        }
    }
    if (accepted.limits.max_control_frame_bytes > hello.limits.max_control_frame_bytes ||
        accepted.limits.max_binary_frame_bytes > hello.limits.max_binary_frame_bytes ||
        accepted.limits.max_slots > hello.limits.max_slots ||
        accepted.limits.max_tensor_bytes > hello.limits.max_tensor_bytes ||
        accepted.limits.max_queue_depth > hello.limits.max_queue_depth ||
        accepted.limits.max_log_bytes > hello.limits.max_log_bytes ||
        accepted.limits.max_string_length > hello.limits.max_string_length) {
        fail_fatal("handshake_rejected", "accepted limits exceed worker limits");
        return false;
    }
    bool placement = false;
    for (const auto& feature : accepted.features) {
        if (feature == "placement") placement = true;
    }
    {
        std::lock_guard<std::mutex> lock(limits_mutex_);
        handshake_done_ = true;
        negotiated_limits_ = accepted.limits;
        placement_feature_.store(placement, std::memory_order_relaxed);
    }
    {
        std::lock_guard<std::mutex> lock(state_mutex_);
        handshaking_ = false;
        limits_ = accepted.limits;
        slot_used_.assign(static_cast<size_t>(limits_.max_slots), false);
    }
    log_event("handshake_accepted", "minor=" + std::to_string(accepted.chosen_minor));
    return true;
}

bool FocusWorkerCore::handle_control(const JsonValue& control) {
    if (!control.is_object()) {
        fail_fatal("protocol_error", "control root must be an object");
        return false;
    }
    const JsonValue* type_value = control.find("type");
    if (!type_value || !type_value->is_string()) {
        fail_fatal("protocol_error", "missing control type");
        return false;
    }
    const std::string& type = type_value->string_value;
    if (type.size() > 32) {
        fail_fatal("protocol_error", "control type too long");
        return false;
    }
    if (type == "heartbeat") return handle_heartbeat(control);
    if (type == "submitJob") return handle_submit_job(control);
    if (type == "cancelJob") return handle_cancel_job(control);
    if (type == "loadModel") return handle_load_model(control);
    if (type == "unloadModel") return handle_unload_model(control);
    fail_fatal("protocol_error", "unknown control type");
    return false;
}

bool FocusWorkerCore::handle_heartbeat(const JsonValue& control) {
    std::string error;
    if (!require_only(control, {"type", "seq"}, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    int64_t seq = 0;
    if (!require_int(control, "seq", 0, std::numeric_limits<int64_t>::max(), seq, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    JsonValue reply = JsonValue::make_object();
    reply.set("type", JsonValue::make_string("heartbeatAck"));
    reply.set("seq", JsonValue::make_int(seq));
    emit_control(reply);
    return true;
}

bool FocusWorkerCore::handle_submit_job(const JsonValue& control) {
    std::string error;
    if (!require_only(control,
                      {"type", "requestId", "sessionId", "trackEpoch", "generation", "deadlineMonoMs",
                       "sampleStart", "sampleCount", "expectedDims", "artifactSha256"},
                      &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    auto job = std::make_shared<Job>();
    int64_t value = 0;
    if (!require_int(control, "requestId", 1, std::numeric_limits<int64_t>::max(), job->request_id, &error) ||
        !require_string(control, "sessionId", job->session_id, 128, false, &error) ||
        !require_int(control, "trackEpoch", 0, std::numeric_limits<int64_t>::max(), job->track_epoch, &error) ||
        !require_int(control, "generation", 0, std::numeric_limits<int64_t>::max(), job->generation, &error) ||
        !require_int(control, "deadlineMonoMs", 0, std::numeric_limits<int64_t>::max(), job->deadline_mono_ms,
                     &error) ||
        !require_int(control, "sampleStart", 0, std::numeric_limits<int64_t>::max(), job->sample_start, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    if (!require_int(control, "sampleCount", 1, 1000000, value, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    job->sample_count = static_cast<int32_t>(value);
    if (!valid_safe_id(job->session_id, 128)) {
        fail_fatal("protocol_error", "invalid sessionId");
        return false;
    }
    if (!parse_dims(control, "expectedDims", negotiated_limits(), job->expected_dims, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    if (!require_string(control, "artifactSha256", job->artifact_sha256, 64, false, &error) ||
        !valid_hex64(job->artifact_sha256)) {
        fail_fatal("protocol_error", "invalid artifactSha256");
        return false;
    }
    const int64_t now = config_.clock_ms();
    {
        std::lock_guard<std::mutex> lock(state_mutex_);
        if (jobs_.count(job->request_id) != 0) {
            // Per-job rejection; do not tear down the worker for a duplicate id.
            JsonValue reject = make_error_control(true, job->request_id, "duplicate_request", "request is already active");
            emit_control(reject);
            return true;
        }
        if (job->artifact_sha256 != hello_.artifact.sha256) {
            JsonValue reject = make_error_control(true, job->request_id, "artifact_mismatch", "artifact does not match negotiated model");
            emit_control(reject);
            return true;
        }
        if (now > job->deadline_mono_ms) {
            JsonValue reject = make_error_control(true, job->request_id, "deadline_expired", "job deadline already expired");
            emit_control(reject);
            return true;
        }
        const size_t max_active = static_cast<size_t>(std::min(negotiated_limits_.max_slots, negotiated_limits_.max_queue_depth));
        if (jobs_.size() >= max_active) {
            JsonValue reject = make_error_control(true, job->request_id, "queue_full", "worker queue or slot limit reached");
            emit_control(reject);
            return true;
        }
        int32_t slot = -1;
        for (size_t i = 0; i < slot_used_.size(); ++i) {
            if (!slot_used_[i]) {
                slot = static_cast<int32_t>(i);
                slot_used_[i] = true;
                break;
            }
        }
        if (slot < 0) {
            JsonValue reject = make_error_control(true, job->request_id, "queue_full", "no free slot");
            emit_control(reject);
            return true;
        }
        job->slot = slot;
        jobs_[job->request_id] = job;
        JsonValue accepted = JsonValue::make_object();
        accepted.set("type", JsonValue::make_string("jobAccepted"));
        accepted.set("requestId", JsonValue::make_int(job->request_id));
        accepted.set("slot", JsonValue::make_int(job->slot));
        accepted.set("generation", JsonValue::make_int(job->generation));
        emit_control(accepted);
    }
    log_event("job_accepted", "slot=" + std::to_string(job->slot));
    return true;
}

bool FocusWorkerCore::handle_tensor(const TensorFrame& tensor) {
    Limits limits;
    {
        std::lock_guard<std::mutex> lk(limits_mutex_);
        limits = negotiated_limits_;
    }
    std::lock_guard<std::mutex> lock(state_mutex_);
    auto it = jobs_.find(tensor.request_id);
    if (it == jobs_.end()) {
        JsonValue reject = make_error_control(true, tensor.request_id, "job_unknown", "tensor for unknown job");
        emit_control(reject);
        return true;
    }
    const std::shared_ptr<Job>& job = it->second;
    if (job->input_ready) {
        emit_error(true, tensor.request_id, "duplicate_input", "tensor input already received");
        remove_job_locked(job);
        return true;
    }
    if (tensor.slot != job->slot) {
        emit_error(true, tensor.request_id, "slot_mismatch", "tensor slot does not match job slot");
        remove_job_locked(job);
        return true;
    }
    if (tensor.epoch != job->track_epoch || tensor.generation != job->generation) {
        emit_error(true, tensor.request_id, "stale_epoch", "tensor epoch or generation is stale");
        remove_job_locked(job);
        return true;
    }
    if (tensor.dims != job->expected_dims) {
        emit_error(true, tensor.request_id, "dimension_mismatch", "tensor dimensions do not match submitJob");
        remove_job_locked(job);
        return true;
    }
    int64_t expected_bytes = 0;
    if (!tensor_byte_count(job->expected_dims, limits.max_tensor_bytes, &expected_bytes) ||
        static_cast<int64_t>(tensor.data.size()) != expected_bytes) {
        emit_error(true, tensor.request_id, "dimension_mismatch", "tensor byte size mismatch");
        remove_job_locked(job);
        return true;
    }
    job->input = decode_float_le(tensor.data);
    job->sequence = tensor.sequence;
    job->input_ready = true;
    last_activity_ms_ = config_.clock_ms();
    job_cv_.notify_all();
    return true;
}

bool FocusWorkerCore::handle_cancel_job(const JsonValue& control) {
    std::string error;
    if (!require_only(control, {"type", "requestId", "sessionId", "reason"}, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    int64_t request_id = 0;
    std::string session_id;
    std::string reason;
    if (!require_int(control, "requestId", 1, std::numeric_limits<int64_t>::max(), request_id, &error) ||
        !require_string(control, "sessionId", session_id, 128, false, &error) ||
        !require_string(control, "reason", reason, 256, false, &error) || !valid_safe_id(session_id, 128)) {
        fail_fatal("protocol_error", error.empty() ? "invalid cancelJob" : error);
        return false;
    }
    std::lock_guard<std::mutex> lock(state_mutex_);
    auto it = jobs_.find(request_id);
    if (it != jobs_.end() && it->second->session_id == session_id) {
        const std::shared_ptr<Job> job = it->second;
        job->cancel.store(true, std::memory_order_relaxed);
        remove_job_locked(job);
        log_event("job_cancelled");
    }
    return true;
}

bool FocusWorkerCore::handle_load_model(const JsonValue& control) {
    std::string error;
    if (!require_only(control, {"type", "artifactSha256", "generation"}, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    std::string sha;
    int64_t generation = 0;
    if (!require_string(control, "artifactSha256", sha, 64, false, &error) || !valid_hex64(sha) ||
        !require_int(control, "generation", 0, std::numeric_limits<int64_t>::max(), generation, &error)) {
        fail_fatal("protocol_error", error.empty() ? "invalid loadModel" : error);
        return false;
    }
    if (sha != hello_.artifact.sha256) {
        emit_error(false, 0, "artifact_mismatch", "loadModel artifact does not match negotiated token");
        return true;
    }
    std::string path;
    std::string code;
    std::string message;
    if (!resolve_model_path(sha, &path, &code, &message)) {
        emit_error(false, 0, code, message);
        return true;
    }
    bool want_dml = false;
    if (config_.provider == WorkerProvider::DML) want_dml = true;
    else if (config_.provider == WorkerProvider::CPU) want_dml = false;
    else want_dml = probe_.ort_available && probe_.dml_available;
    std::string fail_code;
    std::string fail_message;
    bool ok = false;
    bool loaded_now = false;
    {
        std::lock_guard<std::mutex> rt_lock(runtime_mutex_);
        bool was_loaded = false;
        {
            std::lock_guard<std::mutex> lock(state_mutex_);
            was_loaded = model_loaded_;
        }
        if (was_loaded) runtime_->unload();
        ok = runtime_->load_model(path, want_dml, &fail_code, &fail_message);
        loaded_now = ok && runtime_->model_loaded();
    }
    if (!ok) {
        {
            std::lock_guard<std::mutex> lock(state_mutex_);
            model_loaded_ = false;
            model_generation_ = 0;
        }
        emit_error(false, 0, fail_code.empty() ? "model_load_failed" : fail_code, fail_message);
        return true;
    }
    {
        std::lock_guard<std::mutex> lock(state_mutex_);
        model_loaded_ = loaded_now;
        model_generation_ = generation;
    }
    log_event("model_loaded");
    return true;
}

bool FocusWorkerCore::handle_unload_model(const JsonValue& control) {
    std::string error;
    if (!require_only(control, {"type", "generation"}, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    int64_t generation = 0;
    if (!require_int(control, "generation", 0, std::numeric_limits<int64_t>::max(), generation, &error)) {
        fail_fatal("protocol_error", error);
        return false;
    }
    bool active_jobs = false;
    {
        std::lock_guard<std::mutex> lock(state_mutex_);
        active_jobs = !jobs_.empty();
    }
    if (active_jobs) {
        fail_fatal("invalid_state", "cannot unload model while jobs are active");
        return false;
    }
    std::lock_guard<std::mutex> rt_lock(runtime_mutex_);
    runtime_->unload();
    {
        std::lock_guard<std::mutex> lock(state_mutex_);
        model_loaded_ = false;
        model_generation_ = 0;
    }
    log_event("model_unloaded");
    return true;
}

bool FocusWorkerCore::resolve_model_path(const std::string& artifact_sha256, std::string* path, std::string* code,
                                         std::string* message) const {
    if (artifact_sha256 != hello_.artifact.sha256) {
        if (code) *code = "artifact_mismatch";
        if (message) *message = "artifact token mismatch";
        return false;
    }
    if (!valid_path_segment(hello_.artifact.id, 96) || !valid_path_segment(hello_.artifact.version, 96) ||
        !valid_path_segment(config_.model_file_name, 128) || config_.model_root.empty()) {
        if (code) *code = "model_missing";
        if (message) *message = "managed model path configuration is invalid";
        return false;
    }
    const std::string id_dir = join_path(config_.model_root, hello_.artifact.id);
    const std::string version_dir = join_path(id_dir, hello_.artifact.version);
    const std::string full = join_path(version_dir, config_.model_file_name);
    {
        std::ifstream probe(full, std::ios::binary);
        if (!probe) {
            if (code) *code = "model_missing";
            if (message) *message = "verified model file is not installed";
            return false;
        }
    }
    const std::string actual = sha256_file_hex(full, 1024ULL * 1024ULL * 1024ULL);
    if (actual.empty()) {
        if (code) *code = "io_error";
        if (message) *message = "cannot read verified model file";
        return false;
    }
    if (actual != artifact_sha256) {
        if (code) *code = "artifact_corrupt";
        if (message) *message = "installed model digest does not match verified descriptor";
        return false;
    }
    if (path) *path = full;
    return true;
}

void FocusWorkerCore::remove_job_locked(const std::shared_ptr<Job>& job) {
    if (job->removed) return;
    job->removed = true;
    if (job->slot >= 0 && static_cast<size_t>(job->slot) < slot_used_.size()) {
        slot_used_[static_cast<size_t>(job->slot)] = false;
    }
    auto it = jobs_.find(job->request_id);
    if (it != jobs_.end() && it->second == job) jobs_.erase(it);
    job_cv_.notify_all();
}

JsonValue FocusWorkerCore::placement_report_json(const std::shared_ptr<Job>& job,
                                                 const PlacementInfo& placement) const {
    JsonValue report = JsonValue::make_object();
    report.set("type", JsonValue::make_string("placementReport"));
    report.set("generation", JsonValue::make_int(job->generation));
    report.set("sequence", JsonValue::make_int(job->sequence));
    const bool dml = config_.provider == WorkerProvider::DML ||
                     (config_.provider == WorkerProvider::AUTO && probe_.dml_available);
    report.set("requestedAccelerator", JsonValue::make_string(dml ? "GPU" : "CPU"));
    report.set("strict", JsonValue::make_bool(false));
    JsonValue assignments = JsonValue::make_array();
    for (const auto& a : placement.assignments) {
        JsonValue item = JsonValue::make_object();
        item.set("provider", JsonValue::make_string(a.provider));
        item.set("accelerator", JsonValue::make_string(a.accelerator == RuntimeAccel::GPU ? "GPU"
                                                     : a.accelerator == RuntimeAccel::NPU ? "NPU"
                                                                                         : "CPU"));
        if (a.has_node_count) item.set("nodeCount", JsonValue::make_int(a.node_count));
        assignments.push(std::move(item));
    }
    report.set("assignments", assignments);
    JsonValue evidence = JsonValue::make_array();
    for (const auto& e : placement.evidence) {
        JsonValue item = JsonValue::make_object();
        item.set("kind", JsonValue::make_string(e.kind));
        item.set("detail", JsonValue::make_string(e.detail));
        evidence.push(std::move(item));
    }
    report.set("evidence", evidence);
    return report;
}

void FocusWorkerCore::emit_progress_and_result(const std::shared_ptr<Job>& job, const std::vector<float>& output,
                                               const PlacementInfo& placement) {
    if (!sink_) return;
    Limits limits;
    {
        std::lock_guard<std::mutex> lock(limits_mutex_);
        limits = negotiated_limits_;
    }
    std::lock_guard<std::mutex> out_lock(output_mutex_);
    auto write_control = [&](const JsonValue& control) {
        std::vector<uint8_t> bytes;
        std::string error;
        if (encode_control_frame(control, limits, bytes, &error)) sink_->write(bytes);
    };
    JsonValue progress = JsonValue::make_object();
    progress.set("type", JsonValue::make_string("jobProgress"));
    progress.set("requestId", JsonValue::make_int(job->request_id));
    progress.set("slot", JsonValue::make_int(job->slot));
    progress.set("epoch", JsonValue::make_int(job->track_epoch));
    progress.set("generation", JsonValue::make_int(job->generation));
    progress.set("progressPermille", JsonValue::make_int(1000));
    progress.set("deadlineMonoMs", JsonValue::make_int(job->deadline_mono_ms));
    write_control(progress);

    JsonValue dims_json = JsonValue::make_array();
    for (int32_t dim : job->expected_dims) dims_json.push(JsonValue::make_int(dim));
    const int64_t byte_length = static_cast<int64_t>(output.size()) * 4LL;
    JsonValue result = JsonValue::make_object();
    result.set("type", JsonValue::make_string("jobResult"));
    result.set("requestId", JsonValue::make_int(job->request_id));
    result.set("slot", JsonValue::make_int(job->slot));
    result.set("epoch", JsonValue::make_int(job->track_epoch));
    result.set("generation", JsonValue::make_int(job->generation));
    result.set("sequence", JsonValue::make_int(job->sequence));
    result.set("dims", dims_json);
    result.set("byteLength", JsonValue::make_int(byte_length));
    write_control(result);

    TensorFrame frame;
    frame.request_id = job->request_id;
    frame.slot = job->slot;
    frame.epoch = job->track_epoch;
    frame.generation = job->generation;
    frame.sequence = job->sequence;
    frame.dims = job->expected_dims;
    frame.data = encode_float_le(output);
    std::vector<uint8_t> tensor_bytes;
    std::string error;
    if (encode_tensor_frame(frame, limits, tensor_bytes, &error)) sink_->write(tensor_bytes);
    if (placement_feature_.load(std::memory_order_relaxed) && (!placement.assignments.empty() || !placement.evidence.empty())) {
        std::vector<uint8_t> report_bytes;
        if (encode_control_frame(placement_report_json(job, placement), limits, report_bytes, &error)) {
            sink_->write(report_bytes);
        }
    }
}

void FocusWorkerCore::job_thread_main() {
    while (true) {
        std::shared_ptr<Job> job;
        {
            std::unique_lock<std::mutex> lock(state_mutex_);
            job_cv_.wait_for(lock, std::chrono::milliseconds(50), [&]() {
                if (stopping_ || exiting_) return true;
                for (const auto& entry : jobs_) {
                    if (entry.second->input_ready && !entry.second->started) return true;
                }
                return false;
            });
            if (stopping_ || exiting_) break;
            std::shared_ptr<Job> best;
            for (const auto& entry : jobs_) {
                const auto& candidate = entry.second;
                if (!candidate->input_ready || candidate->started || candidate->removed) continue;
                if (!best || candidate->deadline_mono_ms < best->deadline_mono_ms ||
                    (candidate->deadline_mono_ms == best->deadline_mono_ms &&
                     candidate->request_id < best->request_id)) {
                    best = candidate;
                }
            }
            if (!best) continue;
            best->started = true;
            job = best;
        }
        if (!job) continue;
        const int64_t now = config_.clock_ms();
        if (job->cancel.load(std::memory_order_relaxed) || now > job->deadline_mono_ms) {
            std::lock_guard<std::mutex> lock(state_mutex_);
            if (!job->removed) {
                if (now > job->deadline_mono_ms && !job->deadline_notified) {
                    job->deadline_notified = true;
                    emit_error(true, job->request_id, "deadline_expired", "job deadline expired");
                }
                remove_job_locked(job);
            }
            continue;
        }

        std::vector<float> output;
        std::string error_code;
        std::string error_message;
        bool ok = false;
        PlacementInfo placement;
        {
            std::lock_guard<std::mutex> rt_lock(runtime_mutex_);
            // Ensure the model is loaded for this job generation (lazy load covers a job arriving
            // right after loadModel in the same queue).
            bool loaded = false;
            bool generation_ok = true;
            {
                std::lock_guard<std::mutex> lock(state_mutex_);
                loaded = model_loaded_;
                if (loaded && model_generation_ != job->generation) generation_ok = false;
            }
            if (!loaded && runtime_) {
                std::string path;
                std::string code;
                std::string message;
                if (resolve_model_path(job->artifact_sha256, &path, &code, &message)) {
                    bool want_dml = config_.provider == WorkerProvider::DML ||
                                    (config_.provider == WorkerProvider::AUTO && probe_.ort_available &&
                                     probe_.dml_available);
                    if (config_.provider == WorkerProvider::DML && (!probe_.ort_available || !probe_.dml_available)) {
                        code = "dml_unavailable";
                        message = "DirectML execution provider is not available";
                    } else if (config_.provider == WorkerProvider::CPU && !probe_.ort_available) {
                        code = "runtime_unavailable";
                        message = "ONNX Runtime CPU provider is not available";
                    } else if (runtime_->load_model(path, want_dml, &code, &message)) {
                        loaded = true;
                        std::lock_guard<std::mutex> lock(state_mutex_);
                        model_loaded_ = true;
                        model_generation_ = job->generation;
                        log_event("model_loaded");
                    }
                } else {
                    error_code = code;
                    error_message = message;
                }
                if (!loaded && error_code.empty()) {
                    error_code = code.empty() ? "model_load_failed" : code;
                    error_message = message.empty() ? "model load failed" : message;
                }
            }
            if (generation_ok && loaded && !job->cancel.load(std::memory_order_relaxed)) {
                ok = runtime_->run(job->input, job->expected_dims, job->cancel, &output, &error_code, &error_message);
                if (ok && runtime_) placement = runtime_->placement();
            } else if (generation_ok && loaded) {
                error_code = "cancelled";
                error_message = "job cancelled";
            } else if (!generation_ok) {
                error_code = "stale_epoch";
                error_message = "job generation is stale";
            }
        }

        {
            std::lock_guard<std::mutex> lock(state_mutex_);
            if (job->removed || job->cancel.load(std::memory_order_relaxed) || stopping_ || exiting_) {
                remove_job_locked(job);
                continue;
            }
            const int64_t finished_ms = config_.clock_ms();
            if (finished_ms > job->deadline_mono_ms) {
                if (!job->deadline_notified) {
                    job->deadline_notified = true;
                    emit_error(true, job->request_id, "deadline_expired", "job deadline expired during inference");
                }
                remove_job_locked(job);
                continue;
            }
            if (!ok) {
                if (error_code != "cancelled") {
                    emit_error(true, job->request_id, error_code.empty() ? "run_failed" : error_code, error_message);
                }
                remove_job_locked(job);
                continue;
            }
            int64_t expected_bytes = 0;
            bool valid_output = tensor_byte_count(job->expected_dims, negotiated_limits_.max_tensor_bytes, &expected_bytes) &&
                                static_cast<int64_t>(output.size()) * 4LL == expected_bytes;
            if (valid_output) {
                for (float v : output) {
                    if (!std::isfinite(v)) {
                        valid_output = false;
                        break;
                    }
                }
            }
            if (!valid_output) {
                emit_error(true, job->request_id, "invalid_output", "inference output is invalid or non-finite");
                remove_job_locked(job);
                continue;
            }
            emit_progress_and_result(job, output, placement);
            remove_job_locked(job);
            last_activity_ms_ = config_.clock_ms();
        }
    }
}

bool FocusWorkerCore::on_tick(int64_t now_ms) {
    std::lock_guard<std::mutex> lock(state_mutex_);
    std::vector<std::shared_ptr<Job>> expired;
    for (const auto& entry : jobs_) {
        const auto& job = entry.second;
        if (!job->removed && !job->deadline_notified && now_ms > job->deadline_mono_ms) {
            job->deadline_notified = true;
            job->cancel.store(true, std::memory_order_relaxed);
            expired.push_back(job);
        }
    }
    for (const auto& job : expired) {
        emit_error(true, job->request_id, "deadline_expired", "job deadline expired");
        remove_job_locked(job);
    }
    if (config_.idle_exit_ms > 0 && jobs_.empty() && !exiting_ && !stopping_ &&
        now_ms - last_activity_ms_ >= static_cast<int64_t>(config_.idle_exit_ms)) {
        exiting_ = true;
        stopping_ = true;
        log_event("idle_exit");
        job_cv_.notify_all();
        return true;
    }
    return false;
}

void FocusWorkerCore::abort_with_error(const std::string& code, const std::string& message) {
    fail_fatal(code, message);
}

void FocusWorkerCore::stop() {
    {
        std::lock_guard<std::mutex> lock(state_mutex_);
        stopping_ = true;
        exiting_ = true;
        for (auto& entry : jobs_) entry.second->cancel.store(true, std::memory_order_relaxed);
        jobs_.clear();
        slot_used_.assign(static_cast<size_t>(limits_.max_slots), false);
    }
    job_cv_.notify_all();
    join();
}

void FocusWorkerCore::join() {
    if (job_thread_.joinable()) {
        if (job_thread_.get_id() == std::this_thread::get_id()) return;
        job_thread_.join();
    }
    std::lock_guard<std::mutex> rt_lock(runtime_mutex_);
    if (runtime_) runtime_->unload();
    std::lock_guard<std::mutex> lock(state_mutex_);
    model_loaded_ = false;
}

}  // namespace focus_worker
