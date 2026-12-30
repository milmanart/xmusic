#include "focus_worker/protocol.h"

#include <algorithm>
#include <cstring>

namespace focus_worker {

namespace {

bool fail(std::string* error, const std::string& msg) {
    if (error) *error = msg;
    return false;
}

bool require_only(const JsonValue& obj, const std::vector<const char*>& allowed, std::string* error) {
    if (!obj.is_object()) return fail(error, "expected object");
    for (const auto& entry : obj.object_value) {
        bool found = false;
        for (const char* key : allowed) {
            if (entry.first == key) {
                found = true;
                break;
            }
        }
        if (!found) return fail(error, "unknown field '" + entry.first + "'");
    }
    return true;
}

bool require_string(const JsonValue& obj, const char* key, std::string& out, size_t max_len, bool allow_empty,
                    std::string* error) {
    const JsonValue* value = obj.find(key);
    if (!value) return fail(error, std::string("missing field '") + key + "'");
    if (!value->is_string()) return fail(error, std::string("field '") + key + "' must be a string");
    if (value->string_value.empty() && !allow_empty) return fail(error, std::string("field '") + key + "' is empty");
    if (value->string_value.size() > max_len) return fail(error, std::string("field '") + key + "' is too long");
    for (unsigned char c : value->string_value) {
        if (c < 0x20 || c == 0x7f) return fail(error, std::string("field '") + key + "' contains control characters");
    }
    out = value->string_value;
    return true;
}

bool require_int(const JsonValue& obj, const char* key, int64_t min, int64_t max, int64_t& out, std::string* error) {
    const JsonValue* value = obj.find(key);
    if (!value) return fail(error, std::string("missing field '") + key + "'");
    if (!value->is_int()) return fail(error, std::string("field '") + key + "' must be an integer");
    if (value->int_value < min || value->int_value > max) {
        return fail(error, std::string("field '") + key + "' is out of range");
    }
    out = value->int_value;
    return true;
}

bool parse_features(const JsonValue& obj, const char* key, std::vector<std::string>& out, std::string* error) {
    const JsonValue* value = obj.find(key);
    if (!value || !value->is_array()) return fail(error, std::string("field '") + key + "' must be an array");
    if (value->array_value.size() > 64) return fail(error, std::string("field '") + key + "' has too many entries");
    out.clear();
    for (const auto& item : value->array_value) {
        if (!item.is_string()) return fail(error, std::string("'") + key + "' entries must be strings");
        if (!valid_feature_name(item.string_value)) return fail(error, "invalid feature name");
        if (std::find(out.begin(), out.end(), item.string_value) != out.end()) {
            return fail(error, "duplicate feature name");
        }
        out.push_back(item.string_value);
    }
    return true;
}

JsonValue features_json(const std::vector<std::string>& features) {
    JsonValue arr = JsonValue::make_array();
    std::vector<std::string> sorted = features;
    std::sort(sorted.begin(), sorted.end());
    sorted.erase(std::unique(sorted.begin(), sorted.end()), sorted.end());
    for (const auto& f : sorted) arr.push(JsonValue::make_string(f));
    return arr;
}

uint32_t read_u32_be(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
}

int32_t read_i32_be(const uint8_t* p) { return static_cast<int32_t>(read_u32_be(p)); }

int64_t read_i64_be(const uint8_t* p) {
    uint64_t hi = read_u32_be(p);
    uint64_t lo = read_u32_be(p + 4);
    return static_cast<int64_t>((hi << 32) | lo);
}

void write_u32_be(std::vector<uint8_t>& out, uint32_t v) {
    out.push_back(static_cast<uint8_t>((v >> 24) & 0xff));
    out.push_back(static_cast<uint8_t>((v >> 16) & 0xff));
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xff));
    out.push_back(static_cast<uint8_t>(v & 0xff));
}

void write_i32_be(std::vector<uint8_t>& out, int32_t v) { write_u32_be(out, static_cast<uint32_t>(v)); }

void write_i64_be(std::vector<uint8_t>& out, int64_t v) {
    const uint64_t u = static_cast<uint64_t>(v);
    write_u32_be(out, static_cast<uint32_t>(u >> 32));
    write_u32_be(out, static_cast<uint32_t>(u & 0xffffffffULL));
}

}  // namespace

bool Limits::valid() const {
    if (max_control_frame_bytes < 1 || max_control_frame_bytes > 4 * 1024 * 1024) return false;
    if (max_binary_frame_bytes < 1 || max_binary_frame_bytes > 64 * 1024 * 1024) return false;
    if (max_slots < 1 || max_slots > 64) return false;
    if (max_tensor_bytes < 1 || max_tensor_bytes > max_binary_frame_bytes) return false;
    if (max_queue_depth < 1 || max_queue_depth > 1024) return false;
    if (max_log_bytes < 1 || max_log_bytes > 1024 * 1024) return false;
    if (max_string_length < 1 || max_string_length > 4096) return false;
    return true;
}

Limits Limits::tightened(const Limits& a, const Limits& b) {
    Limits out;
    out.max_control_frame_bytes = std::min(a.max_control_frame_bytes, b.max_control_frame_bytes);
    out.max_binary_frame_bytes = std::min(a.max_binary_frame_bytes, b.max_binary_frame_bytes);
    out.max_slots = std::min(a.max_slots, b.max_slots);
    out.max_tensor_bytes = std::min(a.max_tensor_bytes, b.max_tensor_bytes);
    out.max_queue_depth = std::min(a.max_queue_depth, b.max_queue_depth);
    out.max_log_bytes = std::min(a.max_log_bytes, b.max_log_bytes);
    out.max_string_length = std::min(a.max_string_length, b.max_string_length);
    return out;
}

JsonValue Limits::to_json() const {
    JsonValue obj = JsonValue::make_object();
    obj.set("maxControlFrameBytes", JsonValue::make_int(max_control_frame_bytes));
    obj.set("maxBinaryFrameBytes", JsonValue::make_int(max_binary_frame_bytes));
    obj.set("maxSlots", JsonValue::make_int(max_slots));
    obj.set("maxTensorBytes", JsonValue::make_int(max_tensor_bytes));
    obj.set("maxQueueDepth", JsonValue::make_int(max_queue_depth));
    obj.set("maxLogBytes", JsonValue::make_int(max_log_bytes));
    obj.set("maxStringLength", JsonValue::make_int(max_string_length));
    return obj;
}

bool Limits::from_json(const JsonValue& value, Limits& out, std::string* error) {
    if (!value.is_object()) return fail(error, "limits must be an object");
    if (!require_only(value,
                      {"maxControlFrameBytes", "maxBinaryFrameBytes", "maxSlots", "maxTensorBytes",
                       "maxQueueDepth", "maxLogBytes", "maxStringLength"},
                      error)) {
        return false;
    }
    int64_t v = 0;
    Limits parsed;
    if (!require_int(value, "maxControlFrameBytes", 1, 2147483647LL, v, error)) return false;
    parsed.max_control_frame_bytes = static_cast<int>(v);
    if (!require_int(value, "maxBinaryFrameBytes", 1, 2147483647LL, v, error)) return false;
    parsed.max_binary_frame_bytes = static_cast<int>(v);
    if (!require_int(value, "maxSlots", 1, 2147483647LL, v, error)) return false;
    parsed.max_slots = static_cast<int>(v);
    if (!require_int(value, "maxTensorBytes", 1, 2147483647LL, v, error)) return false;
    parsed.max_tensor_bytes = static_cast<int>(v);
    if (!require_int(value, "maxQueueDepth", 1, 2147483647LL, v, error)) return false;
    parsed.max_queue_depth = static_cast<int>(v);
    if (!require_int(value, "maxLogBytes", 1, 2147483647LL, v, error)) return false;
    parsed.max_log_bytes = static_cast<int>(v);
    if (!require_int(value, "maxStringLength", 1, 2147483647LL, v, error)) return false;
    parsed.max_string_length = static_cast<int>(v);
    if (!parsed.valid()) return fail(error, "limits are out of range");
    out = parsed;
    return true;
}

bool SampleLayout::valid() const {
    if (sample_rate_hz < 1 || sample_rate_hz > 384000) return false;
    if (channels < 1 || channels > 16) return false;
    if (frames_per_chunk < 1 || frames_per_chunk > 1000000) return false;
    if (format != "f32le" && format != "f32be" && format != "s16le") return false;
    return true;
}

bool SampleLayout::operator==(const SampleLayout& other) const {
    return sample_rate_hz == other.sample_rate_hz && channels == other.channels &&
           frames_per_chunk == other.frames_per_chunk && format == other.format;
}

JsonValue SampleLayout::to_json() const {
    JsonValue obj = JsonValue::make_object();
    obj.set("sampleRateHz", JsonValue::make_int(sample_rate_hz));
    obj.set("channels", JsonValue::make_int(channels));
    obj.set("framesPerChunk", JsonValue::make_int(frames_per_chunk));
    obj.set("format", JsonValue::make_string(format));
    return obj;
}

bool SampleLayout::from_json(const JsonValue& value, SampleLayout& out, std::string* error) {
    if (!value.is_object()) return fail(error, "sampleLayout must be an object");
    if (!require_only(value, {"sampleRateHz", "channels", "framesPerChunk", "format"}, error)) return false;
    SampleLayout parsed;
    int64_t v = 0;
    if (!require_int(value, "sampleRateHz", 1, 384000, v, error)) return false;
    parsed.sample_rate_hz = static_cast<int>(v);
    if (!require_int(value, "channels", 1, 16, v, error)) return false;
    parsed.channels = static_cast<int>(v);
    if (!require_int(value, "framesPerChunk", 1, 1000000, v, error)) return false;
    parsed.frames_per_chunk = static_cast<int>(v);
    if (!require_string(value, "format", parsed.format, 16, false, error)) return false;
    if (!parsed.valid()) return fail(error, "invalid sample layout");
    out = parsed;
    return true;
}

bool valid_hex64(const std::string& value) {
    if (value.size() != 64) return false;
    for (char c : value) {
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}

bool valid_safe_id(const std::string& value, size_t max_len) {
    if (value.empty() || value.size() > max_len) return false;
    const unsigned char first = static_cast<unsigned char>(value[0]);
    if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z') || (first >= '0' && first <= '9'))) {
        return false;
    }
    for (char c : value) {
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' ||
            c == '_' || c == ':' || c == '-') {
            continue;
        }
        return false;
    }
    return true;
}

bool valid_feature_name(const std::string& name) {
    if (name.empty() || name.size() > 32) return false;
    const char first = name[0];
    if (!((first >= 'a' && first <= 'z') || (first >= '0' && first <= '9'))) return false;
    for (char c : name) {
        if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') continue;
        return false;
    }
    return true;
}

bool Artifact::valid() const {
    if (!valid_safe_id(id, 64)) return false;
    if (version.empty() || version.size() > 64) return false;
    {
        const char first = version[0];
        if (!((first >= '0' && first <= '9') || (first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z'))) {
            return false;
        }
    }
    for (char c : version) {
        if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '.' ||
            c == '_' || c == '-' || c == '+') {
            continue;
        }
        return false;
    }
    return valid_hex64(sha256);
}

JsonValue Artifact::to_json() const {
    JsonValue obj = JsonValue::make_object();
    obj.set("id", JsonValue::make_string(id));
    obj.set("version", JsonValue::make_string(version));
    obj.set("sha256", JsonValue::make_string(sha256));
    return obj;
}

bool Artifact::from_json(const JsonValue& value, Artifact& out, std::string* error) {
    if (!value.is_object()) return fail(error, "artifact must be an object");
    if (!require_only(value, {"id", "version", "sha256"}, error)) return false;
    Artifact parsed;
    if (!require_string(value, "id", parsed.id, 64, false, error)) return false;
    if (!require_string(value, "version", parsed.version, 64, false, error)) return false;
    if (!require_string(value, "sha256", parsed.sha256, 64, false, error)) return false;
    if (!parsed.valid()) return fail(error, "invalid artifact identity");
    out = parsed;
    return true;
}

bool Hello::valid(std::string* error) const {
    if (protocol_major < 1 || protocol_major > 1024) return fail(error, "invalid protocolMajor");
    if (minor < 0 || minor > 1024) return fail(error, "invalid minor");
    if (role != "focus-separation") return fail(error, "role mismatch");
    if (app_build.empty() || app_build.size() > 256) return fail(error, "invalid appBuild");
    if (platform.empty() || platform.size() > 64) return fail(error, "invalid platform");
    if (arch.empty() || arch.size() > 64) return fail(error, "invalid arch");
    if (runtime_abi.empty() || runtime_abi.size() > 64) return fail(error, "invalid runtimeAbi");
    if (model_schema.empty() || model_schema.size() > 64) return fail(error, "invalid modelSchema");
    if (!limits.valid()) return fail(error, "invalid limits");
    for (unsigned char c : nonce) {
        if (c < 0x20 || c > 0x7e) return fail(error, "invalid nonce");
    }
    if (nonce.empty() || nonce.size() > 128) return fail(error, "invalid nonce");
    if (!sample_layout.valid()) return fail(error, "invalid sampleLayout");
    if (!artifact.valid()) return fail(error, "invalid artifact");
    if (supported_features.size() > 64 || required_features.size() > 64) return fail(error, "too many features");
    for (const auto& f : supported_features) {
        if (!valid_feature_name(f)) return fail(error, "invalid feature");
    }
    for (const auto& f : required_features) {
        if (!valid_feature_name(f)) return fail(error, "invalid feature");
        if (std::find(supported_features.begin(), supported_features.end(), f) == supported_features.end()) {
            return fail(error, "required feature not supported");
        }
    }
    return true;
}

JsonValue Hello::to_json() const {
    JsonValue obj = JsonValue::make_object();
    obj.set("type", JsonValue::make_string("hello"));
    obj.set("protocolMajor", JsonValue::make_int(protocol_major));
    obj.set("minor", JsonValue::make_int(minor));
    obj.set("role", JsonValue::make_string(role));
    obj.set("appBuild", JsonValue::make_string(app_build));
    obj.set("platform", JsonValue::make_string(platform));
    obj.set("arch", JsonValue::make_string(arch));
    obj.set("runtimeAbi", JsonValue::make_string(runtime_abi));
    obj.set("modelSchema", JsonValue::make_string(model_schema));
    obj.set("limits", limits.to_json());
    obj.set("nonce", JsonValue::make_string(nonce));
    obj.set("supportedFeatures", features_json(supported_features));
    obj.set("requiredFeatures", features_json(required_features));
    obj.set("sampleLayout", sample_layout.to_json());
    obj.set("artifact", artifact.to_json());
    return obj;
}

bool Hello::from_json(const JsonValue& value, Hello& out, std::string* error) {
    if (!value.is_object()) return fail(error, "hello must be an object");
    if (!require_only(value,
                      {"type", "protocolMajor", "minor", "role", "appBuild", "platform", "arch", "runtimeAbi",
                       "modelSchema", "limits", "nonce", "supportedFeatures", "requiredFeatures",
                       "sampleLayout", "artifact"},
                      error)) {
        return false;
    }
    std::string type;
    if (!require_string(value, "type", type, 16, false, error) || type != "hello") {
        return fail(error, "expected hello message");
    }
    Hello parsed;
    int64_t v = 0;
    if (!require_int(value, "protocolMajor", 1, 1024, v, error)) return false;
    parsed.protocol_major = static_cast<int>(v);
    if (!require_int(value, "minor", 0, 1024, v, error)) return false;
    parsed.minor = static_cast<int>(v);
    if (!require_string(value, "role", parsed.role, 32, false, error)) return false;
    if (!require_string(value, "appBuild", parsed.app_build, 256, false, error)) return false;
    if (!require_string(value, "platform", parsed.platform, 64, false, error)) return false;
    if (!require_string(value, "arch", parsed.arch, 64, false, error)) return false;
    if (!require_string(value, "runtimeAbi", parsed.runtime_abi, 64, false, error)) return false;
    if (!require_string(value, "modelSchema", parsed.model_schema, 64, false, error)) return false;
    const JsonValue* limits = value.find("limits");
    if (!limits) return fail(error, "missing limits");
    if (!Limits::from_json(*limits, parsed.limits, error)) return false;
    if (!require_string(value, "nonce", parsed.nonce, 128, false, error)) return false;
    if (!parse_features(value, "supportedFeatures", parsed.supported_features, error)) return false;
    if (!parse_features(value, "requiredFeatures", parsed.required_features, error)) return false;
    const JsonValue* layout = value.find("sampleLayout");
    if (!layout) return fail(error, "missing sampleLayout");
    if (!SampleLayout::from_json(*layout, parsed.sample_layout, error)) return false;
    const JsonValue* artifact = value.find("artifact");
    if (!artifact) return fail(error, "missing artifact");
    if (!Artifact::from_json(*artifact, parsed.artifact, error)) return false;
    if (!parsed.valid(error)) return false;
    out = parsed;
    return true;
}

bool Accepted::valid() const {
    if (chosen_minor < 0 || chosen_minor > 1024) return false;
    if (!limits.valid()) return false;
    if (features.size() > 64) return false;
    for (const auto& f : features) {
        if (!valid_feature_name(f)) return false;
    }
    return true;
}

JsonValue Accepted::to_json() const {
    JsonValue obj = JsonValue::make_object();
    obj.set("type", JsonValue::make_string("accepted"));
    obj.set("chosenMinor", JsonValue::make_int(chosen_minor));
    obj.set("features", features_json(features));
    obj.set("limits", limits.to_json());
    return obj;
}

bool Accepted::from_json(const JsonValue& value, Accepted& out, std::string* error) {
    if (!value.is_object()) return fail(error, "accepted must be an object");
    if (!require_only(value, {"type", "chosenMinor", "features", "limits"}, error)) return false;
    std::string type;
    if (!require_string(value, "type", type, 16, false, error) || type != "accepted") {
        return fail(error, "expected accepted message");
    }
    Accepted parsed;
    int64_t v = 0;
    if (!require_int(value, "chosenMinor", 0, 1024, v, error)) return false;
    parsed.chosen_minor = static_cast<int>(v);
    if (!parse_features(value, "features", parsed.features, error)) return false;
    const JsonValue* limits = value.find("limits");
    if (!limits) return fail(error, "missing limits");
    if (!Limits::from_json(*limits, parsed.limits, error)) return false;
    if (!parsed.valid()) return fail(error, "invalid accepted");
    out = parsed;
    return true;
}

bool tensor_byte_count(const std::vector<int32_t>& dims, int64_t max_bytes, int64_t* out) {
    if (dims.empty() || dims.size() > 4) return false;
    int64_t count = 1;
    for (int32_t dim : dims) {
        if (dim <= 0 || dim > 1000000) return false;
        if (count > 1000000000000LL / dim) return false;
        count *= dim;
    }
    if (count > (2147483647LL - 64) / 4LL) return false;
    const int64_t bytes = count * 4LL;
    if (bytes > max_bytes) return false;
    if (out) *out = bytes;
    return true;
}

const char* frame_status_name(FrameStatus status) {
    switch (status) {
        case FrameStatus::Ok: return "ok";
        case FrameStatus::Eof: return "eof";
        case FrameStatus::Truncated: return "truncated";
        case FrameStatus::TooLarge: return "frame_too_large";
        case FrameStatus::Malformed: return "malformed";
        case FrameStatus::Overflow: return "overflow";
    }
    return "malformed";
}

bool encode_control_frame(const JsonValue& control, const Limits& limits, std::vector<uint8_t>& out, std::string* error) {
    const std::string text = serialize_json(control);
    if (text.empty()) return fail(error, "empty control message");
    const size_t payload = 1 + text.size();
    if (payload > static_cast<size_t>(limits.max_control_frame_bytes) || payload > 0xffffffffULL) {
        return fail(error, "control frame exceeds limit");
    }
    out.clear();
    out.reserve(4 + payload);
    write_u32_be(out, static_cast<uint32_t>(payload));
    out.push_back(static_cast<uint8_t>(kFrameKindControl));
    out.insert(out.end(), text.begin(), text.end());
    return true;
}

bool encode_tensor_frame(const TensorFrame& tensor, const Limits& limits, std::vector<uint8_t>& out, std::string* error) {
    if (tensor.slot < 0 || tensor.slot >= limits.max_slots) return fail(error, "slot out of range");
    if (tensor.request_id < 1 || tensor.epoch < 0 || tensor.generation < 0 || tensor.sequence < 0) {
        return fail(error, "invalid tensor identifiers");
    }
    int64_t expected = 0;
    if (!tensor_byte_count(tensor.dims, limits.max_tensor_bytes, &expected)) {
        return fail(error, "invalid tensor dimensions");
    }
    if (static_cast<int64_t>(tensor.data.size()) != expected) return fail(error, "tensor data size mismatch");
    if (tensor.dims.size() > 255) return fail(error, "invalid rank");
    const size_t body_size = 1 + 1 + 2 + 8 + 4 + 8 + 8 + 8 + 1 + tensor.dims.size() * 4 + 4 + tensor.data.size();
    const size_t payload = 1 + body_size;
    if (payload > static_cast<size_t>(limits.max_binary_frame_bytes) || payload > 0xffffffffULL) {
        return fail(error, "tensor frame exceeds limit");
    }
    out.clear();
    out.reserve(4 + payload);
    write_u32_be(out, static_cast<uint32_t>(payload));
    out.push_back(static_cast<uint8_t>(kFrameKindTensor));
    out.push_back(static_cast<uint8_t>(kTensorHeaderVersion));
    out.push_back(0);
    out.push_back(0);
    out.push_back(0);
    write_i64_be(out, tensor.request_id);
    write_i32_be(out, tensor.slot);
    write_i64_be(out, tensor.epoch);
    write_i64_be(out, tensor.generation);
    write_i64_be(out, tensor.sequence);
    out.push_back(static_cast<uint8_t>(tensor.dims.size()));
    for (int32_t dim : tensor.dims) write_i32_be(out, dim);
    write_i32_be(out, static_cast<int32_t>(tensor.data.size()));
    out.insert(out.end(), tensor.data.begin(), tensor.data.end());
    return true;
}

bool decode_tensor_body(const uint8_t* body, size_t length, const Limits& limits, TensorFrame& out, std::string* error) {
    const size_t fixed_header = 1 + 1 + 2 + 8 + 4 + 8 + 8 + 8 + 1;
    if (length < fixed_header) return fail(error, "tensor header is truncated");
    const uint8_t version = body[0];
    if (version != kTensorHeaderVersion) return fail(error, "unsupported tensor header version");
    if (body[1] != 0 || body[2] != 0 || body[3] != 0) return fail(error, "reserved/pointer fields must be zero");
    size_t pos = 4;
    TensorFrame parsed;
    parsed.request_id = read_i64_be(body + pos);
    pos += 8;
    parsed.slot = read_i32_be(body + pos);
    pos += 4;
    parsed.epoch = read_i64_be(body + pos);
    pos += 8;
    parsed.generation = read_i64_be(body + pos);
    pos += 8;
    parsed.sequence = read_i64_be(body + pos);
    pos += 8;
    const uint8_t rank = body[pos++];
    if (rank < 1 || rank > 4) return fail(error, "invalid tensor rank");
    if (length < pos + static_cast<size_t>(rank) * 4 + 4) return fail(error, "tensor dims truncated");
    parsed.dims.reserve(rank);
    for (uint8_t i = 0; i < rank; ++i) {
        parsed.dims.push_back(read_i32_be(body + pos));
        pos += 4;
    }
    const int32_t byte_length = read_i32_be(body + pos);
    pos += 4;
    if (parsed.slot < 0 || parsed.slot >= limits.max_slots) return fail(error, "slot out of range");
    if (parsed.request_id < 1 || parsed.epoch < 0 || parsed.generation < 0 || parsed.sequence < 0) {
        return fail(error, "invalid tensor identifiers");
    }
    int64_t expected = 0;
    if (!tensor_byte_count(parsed.dims, limits.max_tensor_bytes, &expected)) {
        return fail(error, "invalid tensor dimensions");
    }
    if (byte_length < 0 || static_cast<int64_t>(byte_length) != expected) {
        return fail(error, "tensor byte length mismatch");
    }
    if (length != pos + static_cast<size_t>(byte_length)) return fail(error, "tensor payload length mismatch");
    parsed.data.assign(body + pos, body + length);
    out = std::move(parsed);
    return true;
}

FrameStatus decode_frame(const uint8_t* frame, size_t length, const Limits& limits, Frame& out, std::string* error) {
    if (length < 4) {
        fail(error, "frame header truncated");
        return FrameStatus::Truncated;
    }
    const uint32_t payload_len = read_u32_be(frame);
    if (payload_len == 0) {
        fail(error, "non-positive frame length");
        return FrameStatus::Malformed;
    }
    const size_t global_max = static_cast<size_t>(std::max(limits.max_control_frame_bytes, limits.max_binary_frame_bytes));
    if (payload_len > global_max) {
        fail(error, "frame length exceeds limit");
        return FrameStatus::TooLarge;
    }
    if (static_cast<size_t>(payload_len) > length - 4) {
        fail(error, "frame body truncated");
        return FrameStatus::Truncated;
    }
    if (length != 4 + static_cast<size_t>(payload_len)) {
        fail(error, "trailing bytes after frame");
        return FrameStatus::Malformed;
    }
    const uint8_t kind = frame[4];
    const uint8_t* body = frame + 5;
    const size_t body_len = payload_len - 1;
    if (kind == kFrameKindControl) {
        if (static_cast<size_t>(payload_len) > static_cast<size_t>(limits.max_control_frame_bytes)) {
            fail(error, "control frame exceeds limit");
            return FrameStatus::TooLarge;
        }
        const std::string text(reinterpret_cast<const char*>(body), body_len);
        JsonParseResult parsed = parse_json(text, 16, static_cast<size_t>(limits.max_string_length) > 1024 ? 1024 : static_cast<size_t>(limits.max_string_length));
        if (!parsed.ok) {
            fail(error, "invalid control json: " + parsed.error);
            return FrameStatus::Malformed;
        }
        if (!parsed.value.is_object()) {
            fail(error, "control root must be an object");
            return FrameStatus::Malformed;
        }
        out = Frame();
        out.is_tensor = false;
        out.control = std::move(parsed.value);
        return FrameStatus::Ok;
    }
    if (kind == kFrameKindTensor) {
        if (static_cast<size_t>(payload_len) > static_cast<size_t>(limits.max_binary_frame_bytes)) {
            fail(error, "binary frame exceeds limit");
            return FrameStatus::TooLarge;
        }
        TensorFrame tensor;
        if (!decode_tensor_body(body, body_len, limits, tensor, error)) return FrameStatus::Malformed;
        out = Frame();
        out.is_tensor = true;
        out.tensor = std::move(tensor);
        return FrameStatus::Ok;
    }
    fail(error, "unknown frame kind");
    return FrameStatus::Malformed;
}

FrameStatus read_frame(ReadExactFn read_exact, void* ctx, const Limits& limits, Frame& out, std::string* error,
                       bool* eof) {
    if (eof) *eof = false;
    uint8_t header[4];
    size_t got = 0;
    // The callback is expected to fill the requested bytes or signal EOF; timeout is handled by the
    // caller before invoking read_frame, so here we treat false as EOF/truncation.
    while (got < 4) {
        if (!read_exact(ctx, header + got, 4 - got)) {
            if (got == 0) {
                if (eof) *eof = true;
                return FrameStatus::Eof;
            }
            fail(error, "truncated frame header");
            return FrameStatus::Truncated;
        }
        got = 4;
    }
    const uint32_t payload_len = read_u32_be(header);
    if (payload_len == 0) {
        fail(error, "non-positive frame length");
        return FrameStatus::Malformed;
    }
    const size_t global_max = static_cast<size_t>(std::max(limits.max_control_frame_bytes, limits.max_binary_frame_bytes));
    if (payload_len > global_max || payload_len > 64 * 1024 * 1024) {
        fail(error, "frame length exceeds limit");
        return FrameStatus::TooLarge;
    }
    std::vector<uint8_t> frame(4 + static_cast<size_t>(payload_len));
    std::memcpy(frame.data(), header, 4);
    size_t need = payload_len;
    size_t offset = 4;
    while (need > 0) {
        // Each read_exact call fills at most the remaining length; a partial read returns false
        // and is treated as truncation for the portable callback contract.
        if (!read_exact(ctx, frame.data() + offset, need)) {
            fail(error, "truncated frame body");
            return FrameStatus::Truncated;
        }
        offset += need;
        need = 0;
    }
    return decode_frame(frame.data(), frame.size(), limits, out, error);
}

JsonValue make_error_control(bool has_request_id, int64_t request_id, const std::string& code,
                             const std::string& message) {
    JsonValue obj = JsonValue::make_object();
    obj.set("type", JsonValue::make_string("error"));
    obj.set("requestId", has_request_id ? JsonValue::make_int(request_id) : JsonValue::make_null());
    obj.set("code", JsonValue::make_string(code));
    obj.set("message", JsonValue::make_string(message));
    return obj;
}

}  // namespace focus_worker
