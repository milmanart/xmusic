// Wire protocol for the Windows Focus worker (Wave 4a-P allocation-free control + binary frames).
//
// Frame layout (big-endian):
//   4 bytes payload length (includes the 1-byte kind), 1 byte kind (1 = control JSON, 2 = tensor),
//   payload. Tensor payload (version 1): header fields big-endian, reserved/flags zeroed, requestId
//   i64, slot i32, epoch i64, generation i64, sequence i64, rank u8, dims i32[], byteLength i32,
//   then little-endian float32 tensor data (float bytes are never reinterpreted across endianness).
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "focus_worker/json.h"

namespace focus_worker {

constexpr int kProtocolMajor = 1;
constexpr int kProtocolMinor = 2;
constexpr int kMinSupportedMinor = 1;
constexpr int kMaxSupportedMinor = 3;
constexpr int kFrameKindControl = 1;
constexpr int kFrameKindTensor = 2;
constexpr int kTensorHeaderVersion = 1;
constexpr size_t kHandshakeMaxBytes = 64 * 1024;

struct Limits {
    int max_control_frame_bytes = 64 * 1024;
    int max_binary_frame_bytes = 8 * 1024 * 1024;
    int max_slots = 2;
    int max_tensor_bytes = 4 * 1024 * 1024;
    int max_queue_depth = 4;
    int max_log_bytes = 4096;
    int max_string_length = 256;

    bool valid() const;
    static Limits tightened(const Limits& a, const Limits& b);
    JsonValue to_json() const;
    static bool from_json(const JsonValue& value, Limits& out, std::string* error);
};

struct SampleLayout {
    int sample_rate_hz = 48000;
    int channels = 2;
    int frames_per_chunk = 1024;
    std::string format = "f32le";

    bool valid() const;
    bool operator==(const SampleLayout& other) const;
    JsonValue to_json() const;
    static bool from_json(const JsonValue& value, SampleLayout& out, std::string* error);
};

struct Artifact {
    std::string id;
    std::string version;
    std::string sha256;
    bool valid() const;
    JsonValue to_json() const;
    static bool from_json(const JsonValue& value, Artifact& out, std::string* error);
};

struct Hello {
    int protocol_major = kProtocolMajor;
    int minor = kProtocolMinor;
    std::string role = "focus-separation";
    std::string app_build = "xmusic";
    std::string platform = "windows";
    std::string arch = "x86_64";
    std::string runtime_abi = "xmusic-abi-1";
    std::string model_schema = "mdx-v1";
    Limits limits;
    std::string nonce;
    std::vector<std::string> supported_features;
    std::vector<std::string> required_features;
    SampleLayout sample_layout;
    Artifact artifact;

    bool valid(std::string* error) const;
    JsonValue to_json() const;
    static bool from_json(const JsonValue& value, Hello& out, std::string* error);
};

struct Accepted {
    int chosen_minor = kProtocolMinor;
    std::vector<std::string> features;
    Limits limits;

    bool valid() const;
    JsonValue to_json() const;
    static bool from_json(const JsonValue& value, Accepted& out, std::string* error);
};

bool valid_feature_name(const std::string& name);
bool valid_safe_id(const std::string& value, size_t max_len);
bool valid_hex64(const std::string& value);

// Overflow-safe element/byte count for a 1..4 rank tensor of positive dims.
bool tensor_byte_count(const std::vector<int32_t>& dims, int64_t max_bytes, int64_t* out);

struct TensorFrame {
    int64_t request_id = 0;
    int32_t slot = 0;
    int64_t epoch = 0;
    int64_t generation = 0;
    int64_t sequence = 0;
    std::vector<int32_t> dims;
    std::vector<uint8_t> data;
};

struct Frame {
    bool is_tensor = false;
    JsonValue control;
    TensorFrame tensor;
};

enum class FrameStatus {
    Ok,
    Eof,
    Truncated,
    TooLarge,
    Malformed,
    Overflow,
};

const char* frame_status_name(FrameStatus status);

bool encode_control_frame(const JsonValue& control, const Limits& limits, std::vector<uint8_t>& out, std::string* error);
bool encode_tensor_frame(const TensorFrame& tensor, const Limits& limits, std::vector<uint8_t>& out, std::string* error);
bool decode_tensor_body(const uint8_t* body, size_t length, const Limits& limits, TensorFrame& out, std::string* error);

// Decodes one complete framed message (including the 4-byte length prefix).
FrameStatus decode_frame(const uint8_t* frame, size_t length, const Limits& limits, Frame& out, std::string* error);

// Reads the length-prefixed wire representation from a stream-like reader callback. The callback
// returns >0 bytes read, 0 on timeout/not-ready and <0 on EOF/error.
using ReadExactFn = bool (*)(void* ctx, uint8_t* dst, size_t length);
FrameStatus read_frame(ReadExactFn read_exact, void* ctx, const Limits& limits, Frame& out, std::string* error, bool* eof);

JsonValue make_error_control(bool has_request_id, int64_t request_id, const std::string& code, const std::string& message);

}  // namespace focus_worker
