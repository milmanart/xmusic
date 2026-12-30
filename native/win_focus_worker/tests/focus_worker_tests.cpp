// Portable native tests for the Focus worker core and dynamic runtime loader.
// Build with g++/ASan/UBSan (see README) or through CMake/CTest on any platform.
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "focus_worker/protocol.h"
#include "focus_worker/runtime.h"
#include "focus_worker/sha256.h"
#include "focus_worker/worker.h"

#ifndef FOCUS_FAKE_ORT_DIR
#define FOCUS_FAKE_ORT_DIR "build"
#endif

#ifdef _WIN32
#include <windows.h>
static std::string fake_lib_file() { return std::string(FOCUS_FAKE_ORT_DIR) + "\\onnxruntime.dll"; }
static void set_env(const char* name, const char* value) { _putenv_s(name, value ? value : ""); }
#else
#include <sys/stat.h>
#include <unistd.h>
static std::string fake_lib_file() { return std::string(FOCUS_FAKE_ORT_DIR) + "/libonnxruntime.so"; }
static void set_env(const char* name, const char* value) {
    if (value) setenv(name, value, 1);
    else unsetenv(name);
}
#endif

using namespace focus_worker;

static int g_checks = 0;
static int g_failures = 0;

#define CHECK(cond)                                                              \
    do {                                                                         \
        ++g_checks;                                                              \
        if (!(cond)) {                                                           \
            ++g_failures;                                                        \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        }                                                                        \
    } while (0)

#define CHECK_EQ(a, b)                                                                                   \
    do {                                                                                                 \
        ++g_checks;                                                                                      \
        const auto va = (a);                                                                             \
        const auto vb = (b);                                                                             \
        if (!(va == vb)) {                                                                               \
            ++g_failures;                                                                                \
            std::fprintf(stderr, "FAIL %s:%d: %s != %s\n", __FILE__, __LINE__, #a, #b);                  \
        }                                                                                                \
    } while (0)

namespace {

std::string temp_dir() {
#ifdef _WIN32
    char buf[MAX_PATH] = {};
    GetTempPathA(MAX_PATH, buf);
    std::string base = std::string(buf) + "xmusic-focus-test-" + std::to_string(GetCurrentProcessId());
    CreateDirectoryA(base.c_str(), nullptr);
    return base;
#else
    char tmpl[] = "/tmp/xmusic-focus-test-XXXXXX";
    char* dir = mkdtemp(tmpl);
    return dir ? std::string(dir) : std::string("/tmp");
#endif
}

bool write_text_file(const std::string& path, const std::string& content) {
    std::ofstream out(path, std::ios::binary);
    if (!out) return false;
    out.write(content.data(), static_cast<std::streamsize>(content.size()));
    return out.good();
}

class CaptureSink : public FrameSink {
public:
    bool write(const std::vector<uint8_t>& frame) override {
        std::lock_guard<std::mutex> lock(mutex_);
        frames_.push_back(frame);
        return true;
    }

    std::vector<std::vector<uint8_t>> snapshot() {
        std::lock_guard<std::mutex> lock(mutex_);
        return frames_;
    }

private:
    std::mutex mutex_;
    std::vector<std::vector<uint8_t>> frames_;
};

class CaptureLog : public LogSink {
public:
    void log(const std::string& line) override {
        std::lock_guard<std::mutex> lock(mutex_);
        lines_.push_back(line);
    }

    std::vector<std::string> snapshot() {
        std::lock_guard<std::mutex> lock(mutex_);
        return lines_;
    }

private:
    std::mutex mutex_;
    std::vector<std::string> lines_;
};

std::vector<Frame> decode_all(const std::vector<std::vector<uint8_t>>& raw, const Limits& limits) {
    std::vector<Frame> out;
    for (const auto& bytes : raw) {
        Frame frame;
        std::string error;
        if (decode_frame(bytes.data(), bytes.size(), limits, frame, &error) == FrameStatus::Ok) {
            out.push_back(std::move(frame));
        }
    }
    return out;
}

std::string control_str(const Frame& frame, const char* key) {
    if (frame.is_tensor) return "";
    const JsonValue* v = frame.control.find(key);
    return (v && v->is_string()) ? v->string_value : "";
}

bool is_control_type(const Frame& frame, const char* type) {
    return !frame.is_tensor && control_str(frame, "type") == type;
}

int count_type(const std::vector<Frame>& frames, const char* type) {
    int count = 0;
    for (const auto& frame : frames) {
        if (is_control_type(frame, type)) ++count;
    }
    return count;
}

bool wait_for(const std::function<bool()>& predicate, int timeout_ms = 3000) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (std::chrono::steady_clock::now() < deadline) {
        if (predicate()) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
    return predicate();
}

Frame control_frame(const JsonValue& control) {
    Frame frame;
    frame.is_tensor = false;
    frame.control = control;
    return frame;
}

JsonValue submit_job_json(int64_t request_id, const std::string& sha, const std::vector<int32_t>& dims,
                          int64_t deadline = 100000, int64_t epoch = 7, int64_t generation = 3,
                          int32_t sample_count = 16) {
    JsonValue obj = JsonValue::make_object();
    obj.set("type", JsonValue::make_string("submitJob"));
    obj.set("requestId", JsonValue::make_int(request_id));
    obj.set("sessionId", JsonValue::make_string("session-1"));
    obj.set("trackEpoch", JsonValue::make_int(epoch));
    obj.set("generation", JsonValue::make_int(generation));
    obj.set("deadlineMonoMs", JsonValue::make_int(deadline));
    obj.set("sampleStart", JsonValue::make_int(0));
    obj.set("sampleCount", JsonValue::make_int(sample_count));
    JsonValue dims_json = JsonValue::make_array();
    for (int32_t dim : dims) dims_json.push(JsonValue::make_int(dim));
    obj.set("expectedDims", dims_json);
    obj.set("artifactSha256", JsonValue::make_string(sha));
    return obj;
}

Frame tensor_frame(int64_t request_id, int32_t slot, int64_t epoch, int64_t generation,
                   const std::vector<int32_t>& dims, const std::vector<float>& values, int64_t sequence = 0) {
    Frame frame;
    frame.is_tensor = true;
    frame.tensor.request_id = request_id;
    frame.tensor.slot = slot;
    frame.tensor.epoch = epoch;
    frame.tensor.generation = generation;
    frame.tensor.sequence = sequence;
    frame.tensor.dims = dims;
    frame.tensor.data.resize(values.size() * 4);
    for (size_t i = 0; i < values.size(); ++i) {
        uint32_t bits = 0;
        std::memcpy(&bits, &values[i], sizeof(bits));
        frame.tensor.data[i * 4] = static_cast<uint8_t>(bits & 0xff);
        frame.tensor.data[i * 4 + 1] = static_cast<uint8_t>((bits >> 8) & 0xff);
        frame.tensor.data[i * 4 + 2] = static_cast<uint8_t>((bits >> 16) & 0xff);
        frame.tensor.data[i * 4 + 3] = static_cast<uint8_t>((bits >> 24) & 0xff);
    }
    return frame;
}

std::vector<float> decode_tensor_floats(const TensorFrame& tensor) {
    std::vector<float> out(tensor.data.size() / 4);
    for (size_t i = 0; i < out.size(); ++i) {
        const uint32_t bits = static_cast<uint32_t>(tensor.data[i * 4]) |
                              (static_cast<uint32_t>(tensor.data[i * 4 + 1]) << 8) |
                              (static_cast<uint32_t>(tensor.data[i * 4 + 2]) << 16) |
                              (static_cast<uint32_t>(tensor.data[i * 4 + 3]) << 24);
        std::memcpy(&out[i], &bits, sizeof(float));
    }
    return out;
}

class FakeRuntime : public FocusRuntime {
public:
    RuntimeProbeResult probe_result;
    PlacementInfo placement_info;
    bool fail_load = false;
    std::string fail_load_code = "model_load_failed";
    std::string fail_load_message = "load failed";
    bool fail_run = false;
    std::string fail_run_code = "run_failed";
    std::string fail_run_message = "run failed";
    bool nonfinite_output = false;
    bool fail_query = false;
    std::function<void()> run_hook;
    std::atomic<int> load_calls{0};
    std::atomic<int> run_calls{0};
    std::atomic<int> unload_calls{0};
    std::atomic<bool> run_started{false};
    std::mutex mutex;
    std::string last_path;
    bool loaded = false;
    bool want_dml = false;

    FakeRuntime() {
        probe_result.ort_available = true;
        probe_result.dml_available = true;
        probe_result.bridge_available = true;
        probe_result.ort_version = "1.20.0-fake";
        placement_info.assignments.push_back({"CPUExecutionProvider", RuntimeAccel::CPU, true, 10, false, 0.0});
        placement_info.evidence.push_back({"load_succeeded", "fake cpu load"});
    }

    RuntimeProbeResult probe() override { return probe_result; }

    bool load_model(const std::string& model_path, bool want_dml_flag, std::string* error_code,
                    std::string* error_message) override {
        load_calls.fetch_add(1);
        {
            std::lock_guard<std::mutex> lock(mutex);
            last_path = model_path;
            want_dml = want_dml_flag;
        }
        if (fail_load) {
            if (error_code) *error_code = fail_load_code;
            if (error_message) *error_message = fail_load_message;
            return false;
        }
        loaded = true;
        return true;
    }

    bool run(const std::vector<float>& input, std::vector<int32_t> dims, const std::atomic<bool>& cancel,
             std::vector<float>* output, std::string* error_code, std::string* error_message) override {
        run_calls.fetch_add(1);
        run_started.store(true);
        if (run_hook) run_hook();
        if (cancel.load(std::memory_order_relaxed)) {
            if (error_code) *error_code = "cancelled";
            if (error_message) *error_message = "cancelled";
            return false;
        }
        if (fail_run) {
            if (error_code) *error_code = fail_run_code;
            if (error_message) *error_message = fail_run_message;
            return false;
        }
        int64_t count = 1;
        for (int32_t dim : dims) count *= dim;
        if (static_cast<int64_t>(input.size()) != count || !output) {
            if (error_code) *error_code = "invalid_input";
            if (error_message) *error_message = "bad input";
            return false;
        }
        output->resize(input.size());
        for (size_t i = 0; i < input.size(); ++i) {
            (*output)[i] = nonfinite_output && i == 0 ? std::nanf("") : input[i] * 2.0f;
        }
        return true;
    }

    PlacementInfo placement() const override { return placement_info; }
    void unload() override {
        unload_calls.fetch_add(1);
        loaded = false;
    }
    bool model_loaded() const override { return loaded; }
};

// Creates a temp managed store file and returns (dir, sha). `dir` contains model.onnx.
struct TempModel {
    std::string root;
    std::string sha;
    std::string path;
};

TempModel make_temp_model(const std::string& content) {
    TempModel model;
    model.root = temp_dir();
#ifdef _WIN32
    const std::string id_dir = model.root + "\\focus-model";
    const std::string version_dir = id_dir + "\\1.0.0";
    CreateDirectoryA(id_dir.c_str(), nullptr);
    CreateDirectoryA(version_dir.c_str(), nullptr);
    model.path = version_dir + "\\model.onnx";
#else
    const std::string id_dir = model.root + "/focus-model";
    const std::string version_dir = id_dir + "/1.0.0";
    mkdir(id_dir.c_str(), 0700);
    mkdir(version_dir.c_str(), 0700);
    model.path = version_dir + "/model.onnx";
#endif
    write_text_file(model.path, content);
    model.sha = sha256_file_hex(model.path);
    return model;
}

WorkerConfig make_config(const TempModel& model, FakeRuntime* runtime, int64_t* clock_ptr = nullptr) {
    WorkerConfig cfg;
    cfg.hello.app_build = "xmusic-test";
    cfg.hello.platform = "windows";
    cfg.hello.arch = "x86_64";
    cfg.hello.runtime_abi = "xmusic-abi-1";
    cfg.hello.model_schema = "mdx-v1";
    cfg.hello.limits = Limits();
    cfg.hello.sample_layout = SampleLayout();
    cfg.hello.nonce = "nonce-test-1";
    cfg.hello.artifact.id = "focus-model";
    cfg.hello.artifact.version = "1.0.0";
    cfg.hello.artifact.sha256 = model.sha;
    cfg.model_root = model.root;
    cfg.model_file_name = "model.onnx";
    cfg.provider = WorkerProvider::CPU;
    if (clock_ptr) {
        cfg.clock_ms = [clock_ptr]() { return *clock_ptr; };
    } else {
        cfg.clock_ms = []() { return static_cast<int64_t>(1000); };
    }
    (void)runtime;
    return cfg;
}

struct CoreFixture {
    TempModel model;
    FakeRuntime* runtime = nullptr;
    std::unique_ptr<FakeRuntime> runtime_owner;
    CaptureSink sink;
    CaptureLog log;
    std::unique_ptr<FocusWorkerCore> core;
    Limits hello_limits;
    int64_t clock_ms = 1000;

    CoreFixture() {
        model = make_temp_model("fake-onnx-model-bytes-1234567890");
        runtime_owner = std::make_unique<FakeRuntime>();
        runtime = runtime_owner.get();
        WorkerConfig cfg = make_config(model, runtime);
        cfg.clock_ms = [this]() { return clock_ms; };
        core = std::make_unique<FocusWorkerCore>(cfg, std::move(runtime_owner), &sink, &log);
        core->start();
    }

    std::vector<Frame> frames() {
        const Limits limits = core->handshake_completed() ? core->negotiated_limits() : core->hello().limits;
        return decode_all(sink.snapshot(), limits);
    }

    bool accept_handshake(std::vector<std::string> features = {"separate", "cancel", "progress", "placement"},
                          Limits limits = Limits()) {
        if (!core->handshake_completed()) {
            // Wait for the Hello frame if the thread just started.
            wait_for([&]() { return !sink.snapshot().empty(); });
        }
        Accepted accepted;
        accepted.chosen_minor = 2;
        accepted.features = std::move(features);
        accepted.limits = limits;
        return core->handle_frame(control_frame(accepted.to_json()));
    }

    std::vector<Frame> frames_of(const char* type) {
        std::vector<Frame> out;
        for (auto& f : frames()) {
            if (is_control_type(f, type)) out.push_back(std::move(f));
        }
        return out;
    }

};

}  // namespace

// ------------------------------------------------------------------------------------------------
// Codec / JSON tests
// ------------------------------------------------------------------------------------------------

static void test_json_and_protocol_codec() {
    JsonParseResult parsed = parse_json("{\"a\":1,\"b\":\"x\",\"c\":[true,null,-2]}");
    CHECK(parsed.ok);
    CHECK(parsed.value.find("a") && parsed.value.find("a")->int_value == 1);
    CHECK(!parse_json("{\"a\":1,\"a\":2}").ok);
    CHECK(!parse_json("{\"a\":1} trailing").ok);
    CHECK(!parse_json("{\"a\":01}").ok);
    CHECK(!parse_json("{\"a\":1.5}").ok);
    CHECK(!parse_json("{\"a\":999999999999999999999999}").ok);
    CHECK(!parse_json("{\"a\":\"\\uD800\"}").ok);
    CHECK(parse_json("{\"a\":-9223372036854775808}").ok);
    CHECK(parse_json("{\"a\":9223372036854775807}").ok);
    CHECK(!parse_json("{\"a\":9223372036854775808}").ok);
    JsonValue built = JsonValue::make_object();
    built.set("s", JsonValue::make_string("a\"b\\c\n"));
    CHECK(serialize_json(built) == "{\"s\":\"a\\\"b\\\\c\\n\"}");

    Limits limits;
    CHECK(limits.valid());
    Limits tighter = Limits::tightened(limits, Limits{1024, 2048, 1, 512, 1, 128, 64});
    CHECK(tighter.max_slots == 1);
    CHECK(tighter.max_control_frame_bytes == 1024);

    JsonValue control = JsonValue::make_object();
    control.set("type", JsonValue::make_string("heartbeat"));
    control.set("seq", JsonValue::make_int(5));
    std::vector<uint8_t> bytes;
    std::string error;
    CHECK(encode_control_frame(control, limits, bytes, &error));
    Frame frame;
    CHECK(decode_frame(bytes.data(), bytes.size(), limits, frame, &error) == FrameStatus::Ok);
    CHECK(!frame.is_tensor);
    CHECK(is_control_type(frame, "heartbeat"));

    TensorFrame tensor;
    tensor.request_id = 7;
    tensor.slot = 1;
    tensor.epoch = 2;
    tensor.generation = 3;
    tensor.sequence = 0;
    tensor.dims = {1, 2, 4};
    tensor.data.assign(32, 0x3f);
    CHECK(encode_tensor_frame(tensor, limits, bytes, &error));
    CHECK(decode_frame(bytes.data(), bytes.size(), limits, frame, &error) == FrameStatus::Ok);
    CHECK(frame.is_tensor);
    CHECK_EQ(frame.tensor.request_id, 7);
    CHECK_EQ(frame.tensor.slot, 1);
    CHECK(frame.tensor.dims == std::vector<int32_t>({1, 2, 4}));
    CHECK_EQ(frame.tensor.data.size(), static_cast<size_t>(32));

    // Truncated / trailing / oversized / bad kind
    CHECK(decode_frame(bytes.data(), bytes.size() - 1, limits, frame, &error) == FrameStatus::Truncated);
    std::vector<uint8_t> trailing = bytes;
    trailing.push_back(0);
    CHECK(decode_frame(trailing.data(), trailing.size(), limits, frame, &error) == FrameStatus::Malformed);
    std::vector<uint8_t> oversized = {0, 0, 0, 0};
    CHECK(decode_frame(oversized.data(), oversized.size(), limits, frame, &error) == FrameStatus::Malformed);
    std::vector<uint8_t> huge = {0x7f, 0xff, 0xff, 0xff, 1};
    CHECK(decode_frame(huge.data(), huge.size(), limits, frame, &error) == FrameStatus::TooLarge);
    std::vector<uint8_t> bad_kind = {0, 0, 0, 2, 9, 0};
    CHECK(decode_frame(bad_kind.data(), bad_kind.size(), limits, frame, &error) == FrameStatus::Malformed);

    // Tensor header pointer/reserved fields must be zero
    std::vector<uint8_t> bad_header = bytes;
    bad_header[6] = 1;  // first header byte of tensor body (after length+kind)
    CHECK(decode_frame(bad_header.data(), bad_header.size(), limits, frame, &error) == FrameStatus::Malformed);

    // Dimensions overflow / mismatch / invalid slot
    TensorFrame bad;
    bad.dims = {1000, 1000, 1000, 1000};
    bad.data.assign(4, 0);
    bad.request_id = 1;
    CHECK(!encode_tensor_frame(bad, limits, bytes, &error));
    bad.dims = {1, 2};
    bad.data.assign(7, 0);
    CHECK(!encode_tensor_frame(bad, limits, bytes, &error));
    bad.data.assign(8, 0);
    bad.slot = 5;
    CHECK(!encode_tensor_frame(bad, limits, bytes, &error));
    int64_t bytes_out = 0;
    CHECK(!tensor_byte_count({1000000, 1000000, 1000000}, 1000000000000LL, &bytes_out));
    CHECK(tensor_byte_count({1, 2, 4}, 32, &bytes_out));
    CHECK_EQ(bytes_out, 32);

    Hello hello;
    hello.nonce = "n1";
    hello.supported_features = {"separate", "provider.cpu"};
    hello.required_features = {"separate"};
    hello.artifact.id = "focus-model";
    hello.artifact.version = "1.0.0";
    hello.artifact.sha256 = std::string(64, 'a');
    CHECK(hello.valid(&error));
    JsonValue hello_json = hello.to_json();
    Hello decoded_hello;
    CHECK(Hello::from_json(hello_json, decoded_hello, &error));
    CHECK_EQ(decoded_hello.nonce, hello.nonce);
    CHECK_EQ(decoded_hello.artifact.sha256, hello.artifact.sha256);
    hello_json.set("unknownField", JsonValue::make_int(1));
    CHECK(!Hello::from_json(hello_json, decoded_hello, &error));
}

// ------------------------------------------------------------------------------------------------
// Core worker tests
// ------------------------------------------------------------------------------------------------

static void test_handshake_and_provider_features() {
    CoreFixture fixture;
    CHECK(wait_for([&]() { return !fixture.sink.snapshot().empty(); }));
    std::vector<Frame> frames = fixture.frames();
    CHECK(!frames.empty());
    CHECK(is_control_type(frames[0], "hello"));
    Hello hello;
    std::string error;
    CHECK(Hello::from_json(frames[0].control, hello, &error));
    CHECK_EQ(hello.minor, 2);
    CHECK_EQ(hello.role, "focus-separation");
    bool has_cpu = false;
    bool has_dml = false;
    bool has_placement = false;
    bool has_version = false;
    for (const auto& f : hello.supported_features) {
        if (f == "provider.cpu") has_cpu = true;
        if (f == "provider.dml") has_dml = true;
        if (f == "placement") has_placement = true;
        if (f == "runtime.ort.1.20.0-fake") has_version = true;
    }
    CHECK(has_cpu && has_dml && has_placement && has_version);

    // Invalid accepted (feature not advertised) must be fatal.
    Accepted bad;
    bad.chosen_minor = 2;
    bad.features = {"separate", "not-advertised"};
    bad.limits = Limits();
    CHECK(!fixture.core->handle_frame(control_frame(bad.to_json())));
    CHECK(fixture.core->stop_requested());
    CHECK_EQ(fixture.core->exit_code(), 1);
    fixture.core->stop();
}

static void test_handshake_limits_and_no_runtime_features() {
    TempModel model = make_temp_model("abc");
    auto runtime = std::make_unique<FakeRuntime>();
    runtime->probe_result.ort_available = false;
    runtime->probe_result.dml_available = false;
    WorkerConfig cfg = make_config(model, runtime.get());
    CaptureSink sink;
    CaptureLog log;
    FocusWorkerCore core(cfg, std::move(runtime), &sink, &log);
    core.start();
    CHECK(wait_for([&]() { return !sink.snapshot().empty(); }));
    auto frames = decode_all(sink.snapshot(), cfg.hello.limits);
    CHECK(!frames.empty());
    Hello hello;
    std::string error;
    CHECK(Hello::from_json(frames[0].control, hello, &error));
    for (const auto& f : hello.supported_features) {
        CHECK(f != "provider.cpu" && f != "provider.dml");
    }
    // Accepted limits must not exceed Hello limits.
    Accepted accepted;
    accepted.chosen_minor = 2;
    accepted.features = {"separate"};
    accepted.limits = Limits();
    accepted.limits.max_slots = hello.limits.max_slots + 1;
    CHECK(!core.handle_frame(control_frame(accepted.to_json())));
    CHECK_EQ(core.exit_code(), 1);
    core.stop();
}

static void test_model_token_path_and_load_errors() {
    CoreFixture fixture;
    CHECK(fixture.accept_handshake());
    const std::string sha = fixture.model.sha;

    // loadModel with wrong token -> error, no runtime load.
    JsonValue wrong = JsonValue::make_object();
    wrong.set("type", JsonValue::make_string("loadModel"));
    wrong.set("artifactSha256", JsonValue::make_string(std::string(64, 'b')));
    wrong.set("generation", JsonValue::make_int(3));
    CHECK(fixture.core->handle_frame(control_frame(wrong)));
    CHECK_EQ(fixture.runtime->load_calls.load(), 0);
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") >= 1; }));

    // Corrupt installed file -> artifact_corrupt, still no runtime load.
    write_text_file(fixture.model.path, "tampered-model-bytes");
    JsonValue right = JsonValue::make_object();
    right.set("type", JsonValue::make_string("loadModel"));
    right.set("artifactSha256", JsonValue::make_string(sha));
    right.set("generation", JsonValue::make_int(3));
    CHECK(fixture.core->handle_frame(control_frame(right)));
    CHECK_EQ(fixture.runtime->load_calls.load(), 0);
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") >= 2; }));
    bool saw_corrupt = false;
    for (auto& f : fixture.frames()) {
        if (is_control_type(f, "error")) {
            const JsonValue* code = f.control.find("code");
            if (code && code->string_value == "artifact_corrupt") saw_corrupt = true;
        }
    }
    CHECK(saw_corrupt);

    // Restore valid content and load.
    write_text_file(fixture.model.path, "fake-onnx-model-bytes-1234567890");
    CHECK(fixture.core->handle_frame(control_frame(right)));
    CHECK_EQ(fixture.runtime->load_calls.load(), 1);
    CHECK(fixture.core->model_loaded());
    CHECK(fixture.runtime->last_path.find(fixture.model.root) != std::string::npos);

    // heartbeat proves the loadModel was processed (synchronous ack ordering).
    JsonValue hb = JsonValue::make_object();
    hb.set("type", JsonValue::make_string("heartbeat"));
    hb.set("seq", JsonValue::make_int(1));
    CHECK(fixture.core->handle_frame(control_frame(hb)));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "heartbeatAck") == 1; }));

    // Runtime error message containing a path is redacted in error frames/logs.
    fixture.runtime->fail_load = true;
    fixture.runtime->fail_load_message = "cannot open " + fixture.model.root + "/model.onnx secret-token";
    JsonValue reload = JsonValue::make_object();
    reload.set("type", JsonValue::make_string("loadModel"));
    reload.set("artifactSha256", JsonValue::make_string(sha));
    reload.set("generation", JsonValue::make_int(4));
    CHECK(fixture.core->handle_frame(control_frame(reload)));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") >= 3; }));
    bool redacted = false;
    for (auto& f : fixture.frames()) {
        if (is_control_type(f, "error")) {
            const JsonValue* msg = f.control.find("message");
            if (msg && msg->string_value.find("cannot open") != std::string::npos) {
                redacted = msg->string_value.find(fixture.model.root) == std::string::npos;
            }
        }
    }
    CHECK(redacted);
    for (const auto& line : fixture.log.snapshot()) {
        CHECK(line.find(fixture.model.root) == std::string::npos);
    }
    fixture.core->stop();
}

static void test_path_segment_validation() {
    CHECK(FocusWorkerCore::valid_path_segment("focus-model", 96));
    CHECK(FocusWorkerCore::valid_path_segment("1.0.0", 96));
    CHECK(FocusWorkerCore::valid_path_segment("model.onnx", 128));
    CHECK(!FocusWorkerCore::valid_path_segment("..", 96));
    CHECK(!FocusWorkerCore::valid_path_segment("../x", 96));
    CHECK(!FocusWorkerCore::valid_path_segment("a/b", 96));
    CHECK(!FocusWorkerCore::valid_path_segment("a\\b", 96));
    CHECK(!FocusWorkerCore::valid_path_segment("C:model", 96));
    CHECK(!FocusWorkerCore::valid_path_segment("", 96));
    CHECK(!FocusWorkerCore::valid_path_segment(".hidden", 96));
    std::string raw = "failed /usr/secret/model.onnx and C:\\Users\\me\\model.onnx token=abc\r\n";
    std::string clean = FocusWorkerCore::sanitize_message(raw);
    CHECK(clean.find("/usr/secret") == std::string::npos);
    CHECK(clean.find("C:\\Users") == std::string::npos);
    CHECK(clean.find("model.onnx") == std::string::npos);
    CHECK(clean.find('\n') == std::string::npos);
}

static std::vector<float> tensor_values(size_t count) {
    std::vector<float> values(count);
    for (size_t i = 0; i < count; ++i) values[i] = static_cast<float>(i) * 0.25f - 1.0f;
    return values;
}

static void test_inference_roundtrip_and_placement() {
    CoreFixture fixture;
    CHECK(fixture.accept_handshake());
    const std::string sha = fixture.model.sha;
    std::vector<int32_t> dims = {1, 2, 4};
    std::vector<float> input = tensor_values(8);
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(1, sha, dims, 100000, 7, 3))));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "jobAccepted") == 1; }));
    Frame tensor = tensor_frame(1, 0, 7, 3, dims, input, 9);
    CHECK(fixture.core->handle_frame(tensor));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "jobResult") == 1; }));

    auto frames = fixture.frames();
    CHECK_EQ(count_type(frames, "jobResult"), 1);
    CHECK_EQ(count_type(frames, "placementReport"), 1);
    const TensorFrame* result_tensor = nullptr;
    Frame result_copy;
    for (const auto& f : frames) {
        if (f.is_tensor && f.tensor.request_id == 1) {
            result_copy = f;
            result_tensor = &result_copy.tensor;
        }
    }
    CHECK(result_tensor != nullptr);
    if (result_tensor) {
        CHECK_EQ(result_tensor->slot, 0);
        CHECK_EQ(result_tensor->epoch, 7);
        CHECK_EQ(result_tensor->generation, 3);
        CHECK_EQ(result_tensor->sequence, 9);
        CHECK(result_tensor->dims == dims);
        std::vector<float> output = decode_tensor_floats(*result_tensor);
        CHECK_EQ(output.size(), input.size());
        for (size_t i = 0; i < output.size(); ++i) {
            CHECK(std::fabs(output[i] - input[i] * 2.0f) < 1e-6f);
        }
    }
    bool saw_placement_gpu = false;
    for (const auto& f : frames) {
        if (is_control_type(f, "placementReport")) {
            const JsonValue* accel = f.control.find("requestedAccelerator");
            if (accel && accel->string_value == "CPU") saw_placement_gpu = true;
        }
    }
    CHECK(saw_placement_gpu);
    fixture.core->stop();
}

static void test_tensor_mismatches_and_queue_limits() {
    CoreFixture fixture;
    Limits small_limits;
    small_limits.max_slots = 1;
    small_limits.max_queue_depth = 1;
    CHECK(fixture.accept_handshake({"separate", "cancel", "progress", "placement"}, small_limits));
    const std::string sha = fixture.model.sha;
    std::vector<int32_t> dims = {1, 4};
    std::vector<float> input = tensor_values(4);

    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(1, sha, dims))));
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(2, sha, dims))));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "jobAccepted") == 1 && count_type(fixture.frames(), "error") == 1; }));
    // Duplicate request id while active.
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(1, sha, dims))));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") == 2; }));

    // Wrong slot removes job and emits error.
    CHECK(fixture.core->handle_frame(tensor_frame(1, 1, 7, 3, dims, input)));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") == 3; }));

    // Slot is free again; submit request 3, then wrong epoch tensor.
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(3, sha, dims))));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "jobAccepted") == 2; }));
    CHECK(fixture.core->handle_frame(tensor_frame(3, 0, 6, 3, dims, input)));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") == 4; }));

    // Wrong dims on request 4.
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(4, sha, dims))));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "jobAccepted") == 3; }));
    CHECK(fixture.core->handle_frame(tensor_frame(4, 0, 7, 3, {1, 2}, {1.0f, 2.0f})));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") == 5; }));
    CHECK_EQ(fixture.runtime->run_calls.load(), 0);

    // Malformed job submit (unknown field) is fatal.
    JsonValue bad = submit_job_json(9, sha, dims);
    bad.set("extra", JsonValue::make_int(1));
    CHECK(!fixture.core->handle_frame(control_frame(bad)));
    CHECK_EQ(fixture.core->exit_code(), 1);
    fixture.core->stop();
}

static void test_cancel_running_job_and_slot_reuse() {
    CoreFixture fixture;
    CHECK(fixture.accept_handshake());
    std::mutex hook_mutex;
    std::condition_variable hook_cv;
    bool release_run = false;
    fixture.runtime->run_hook = [&]() {
        std::unique_lock<std::mutex> lock(hook_mutex);
        hook_cv.wait(lock, [&]() { return release_run; });
    };
    const std::string sha = fixture.model.sha;
    std::vector<int32_t> dims = {1, 4};
    std::vector<float> input = tensor_values(4);
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(1, sha, dims))));
    CHECK(fixture.core->handle_frame(tensor_frame(1, 0, 7, 3, dims, input)));
    CHECK(wait_for([&]() { return fixture.runtime->run_started.load(); }));

    JsonValue cancel = JsonValue::make_object();
    cancel.set("type", JsonValue::make_string("cancelJob"));
    cancel.set("requestId", JsonValue::make_int(1));
    cancel.set("sessionId", JsonValue::make_string("session-1"));
    cancel.set("reason", JsonValue::make_string("seek"));
    CHECK(fixture.core->handle_frame(control_frame(cancel)));
    {
        std::lock_guard<std::mutex> lock(hook_mutex);
        release_run = true;
    }
    hook_cv.notify_all();
    CHECK(wait_for([&]() { return fixture.runtime->run_calls.load() == 1; }));
    // Give the job thread a moment to discard the late result; no result/tensor for request 1.
    std::this_thread::sleep_for(std::chrono::milliseconds(40));
    auto frames = fixture.frames();
    CHECK_EQ(count_type(frames, "jobResult"), 0);
    for (const auto& f : frames) {
        CHECK(!(f.is_tensor && f.tensor.request_id == 1));
        CHECK(!(is_control_type(f, "error") && control_str(f, "type") == "error" &&
                f.control.find("requestId") && f.control.find("requestId")->int_value == 1));
    }
    fixture.runtime->run_hook = nullptr;
    // Slot was released: request 2 succeeds on slot 0.
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(2, sha, dims))));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "jobAccepted") == 2; }));
    CHECK(fixture.core->handle_frame(tensor_frame(2, 0, 7, 3, dims, input)));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "jobResult") == 1; }));
    fixture.core->stop();
}

static void test_deadline_and_idle_exit() {
    CoreFixture fixture;
    CHECK(fixture.accept_handshake());
    const std::string sha = fixture.model.sha;
    std::vector<int32_t> dims = {1, 4};
    std::vector<float> input = tensor_values(4);
    fixture.clock_ms = 1000;
    // Already expired at submit time.
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(1, sha, dims, 500))));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") == 1; }));

    // Running job passes deadline; on_tick expires it and late result is discarded.
    std::mutex hook_mutex;
    std::condition_variable hook_cv;
    bool release_run = false;
    fixture.runtime->run_hook = [&]() {
        std::unique_lock<std::mutex> lock(hook_mutex);
        hook_cv.wait(lock, [&]() { return release_run; });
    };
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(2, sha, dims, 2000))));
    CHECK(fixture.core->handle_frame(tensor_frame(2, 0, 7, 3, dims, input)));
    CHECK(wait_for([&]() { return fixture.runtime->run_started.load(); }));
    fixture.clock_ms = 2500;
    CHECK(!fixture.core->on_tick(fixture.clock_ms));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") == 2; }));
    {
        std::lock_guard<std::mutex> lock(hook_mutex);
        release_run = true;
    }
    hook_cv.notify_all();
    CHECK(wait_for([&]() { return fixture.runtime->run_calls.load() == 1; }));
    std::this_thread::sleep_for(std::chrono::milliseconds(40));
    CHECK_EQ(count_type(fixture.frames(), "jobResult"), 0);
    fixture.core->stop();

    // Idle exit after 300s idle when requested.
    TempModel model = make_temp_model("idle");
    auto runtime = std::make_unique<FakeRuntime>();
    int64_t clock = 0;
    WorkerConfig cfg = make_config(model, runtime.get());
    cfg.clock_ms = [&clock]() { return clock; };
    cfg.idle_exit_ms = 300000;
    CaptureSink sink;
    CaptureLog log;
    FocusWorkerCore core(cfg, std::move(runtime), &sink, &log);
    core.start();
    CHECK(wait_for([&]() { return !sink.snapshot().empty(); }));
    clock = 299999;
    CHECK(!core.on_tick(clock));
    clock = 300000;
    CHECK(core.on_tick(clock));
    CHECK(core.stop_requested());
    core.stop();
    CHECK_EQ(core.exit_code(), 0);
}

static void test_unload_and_nonfinite_output() {
    CoreFixture fixture;
    CHECK(fixture.accept_handshake());
    const std::string sha = fixture.model.sha;
    std::vector<int32_t> dims = {1, 4};
    std::vector<float> input = tensor_values(4);

    // Non-finite output is rejected with invalid_output and no tensor frame.
    fixture.runtime->nonfinite_output = true;
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(1, sha, dims))));
    CHECK(fixture.core->handle_frame(tensor_frame(1, 0, 7, 3, dims, input)));
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") == 1; }));
    CHECK_EQ(count_type(fixture.frames(), "jobResult"), 0);
    bool saw_invalid_output = false;
    for (auto& f : fixture.frames()) {
        if (is_control_type(f, "error")) {
            const JsonValue* code = f.control.find("code");
            if (code && code->string_value == "invalid_output") saw_invalid_output = true;
        }
    }
    CHECK(saw_invalid_output);

    // Unload while idle succeeds and calls runtime unload; unload with active job is fatal.
    JsonValue unload = JsonValue::make_object();
    unload.set("type", JsonValue::make_string("unloadModel"));
    unload.set("generation", JsonValue::make_int(0));
    CHECK(fixture.core->handle_frame(control_frame(unload)));
    CHECK(!fixture.core->model_loaded());
    CHECK(fixture.runtime->unload_calls.load() >= 1);

    fixture.runtime->nonfinite_output = false;
    std::mutex hook_mutex;
    std::condition_variable hook_cv;
    bool release_run = false;
    fixture.runtime->run_hook = [&]() {
        std::unique_lock<std::mutex> lock(hook_mutex);
        hook_cv.wait(lock, [&]() { return release_run; });
    };
    CHECK(fixture.core->handle_frame(control_frame(submit_job_json(2, sha, dims))));
    CHECK(fixture.core->handle_frame(tensor_frame(2, 0, 7, 3, dims, input)));
    CHECK(wait_for([&]() { return fixture.runtime->run_started.load() && fixture.runtime->run_calls.load() == 2; }));
    CHECK(!fixture.core->handle_frame(control_frame(unload)));
    {
        std::lock_guard<std::mutex> lock(hook_mutex);
        release_run = true;
    }
    hook_cv.notify_all();
    fixture.core->stop();
}

static void test_log_redaction_and_fatal_protocol() {
    CHECK(FocusWorkerCore::sanitize_message("no path here") == "no path here");
    CHECK(FocusWorkerCore::sanitize_message("") == "error");
    CHECK(FocusWorkerCore::sanitize_message("a /tmp/x b") == "a [redacted] b");
    CoreFixture fixture;
    CHECK(fixture.accept_handshake());
    JsonValue bad = JsonValue::make_object();
    bad.set("type", JsonValue::make_string("heartbeat"));
    bad.set("seq", JsonValue::make_int(-1));
    CHECK(!fixture.core->handle_frame(control_frame(bad)));
    CHECK(fixture.core->stop_requested());
    CHECK_EQ(fixture.core->exit_code(), 1);
    CHECK(wait_for([&]() { return count_type(fixture.frames(), "error") == 1; }));
    fixture.core->stop();
}

// ------------------------------------------------------------------------------------------------
// Dynamic library runtime tests (fake onnxruntime shared library)
// ------------------------------------------------------------------------------------------------

static bool file_readable(const std::string& path) {
    std::ifstream input(path, std::ios::binary);
    return input.good();
}

static void reset_fake_env() {
    set_env("XMUSIC_FAKE_ORT_MODE", nullptr);
    set_env("XMUSIC_FAKE_ORT_FAIL_LOAD", nullptr);
    set_env("XMUSIC_FAKE_ORT_RUN_FAIL", nullptr);
    set_env("XMUSIC_FAKE_ORT_NONFINITE", nullptr);
    set_env("XMUSIC_FAKE_ORT_ECHO", nullptr);
}

static void test_dynamic_runtime_missing_and_bad_libraries() {
    reset_fake_env();
    char dir_tmpl[] = "/tmp/xmusic-focus-missing-XXXXXX";
#ifndef _WIN32
    char* dir = mkdtemp(dir_tmpl);
    const std::string empty_dir = dir ? dir : "/tmp/xmusic-focus-missing";
#else
    const std::string empty_dir = temp_dir() + "-missing";
    CreateDirectoryA(empty_dir.c_str(), nullptr);
#endif
    auto runtime = create_dynamic_ort_runtime(empty_dir);
    RuntimeProbeResult probe = runtime->probe();
    CHECK(!probe.ort_available);
    CHECK(!probe.dml_available);
    CHECK_EQ(probe.reason_code, std::string("runtime_missing"));
    std::string code;
    std::string message;
    CHECK(!runtime->load_model("/tmp/whatever.onnx", false, &code, &message));
    CHECK_EQ(code, std::string("runtime_missing"));

    if (!file_readable(fake_lib_file())) {
        std::fprintf(stderr, "SKIP dynamic library tests: missing %s\n", fake_lib_file().c_str());
        return;
    }
    set_env("XMUSIC_FAKE_ORT_MODE", "bad_api");
    runtime = create_dynamic_ort_runtime(FOCUS_FAKE_ORT_DIR);
    probe = runtime->probe();
    CHECK(!probe.ort_available);
    CHECK_EQ(probe.reason_code, std::string("abi_incompatible"));

    set_env("XMUSIC_FAKE_ORT_MODE", "bad_abi");
    runtime = create_dynamic_ort_runtime(FOCUS_FAKE_ORT_DIR);
    probe = runtime->probe();
    CHECK(!probe.ort_available);
    CHECK_EQ(probe.reason_code, std::string("abi_incompatible"));

    set_env("XMUSIC_FAKE_ORT_MODE", "missing_bridge");
    runtime = create_dynamic_ort_runtime(FOCUS_FAKE_ORT_DIR);
    probe = runtime->probe();
    CHECK(!probe.ort_available);
    CHECK(!probe.bridge_available);
    CHECK(!probe.dml_available);
    CHECK_EQ(probe.reason_code, std::string("abi_incompatible"));
    CHECK(!runtime->load_model("/tmp/whatever.onnx", false, &code, &message));
    CHECK(probe.ort_version == "1.20.0-fake");
    reset_fake_env();
}

static void test_dynamic_runtime_cpu_and_dml() {
    reset_fake_env();
    if (!file_readable(fake_lib_file())) return;

    set_env("XMUSIC_FAKE_ORT_MODE", "cpu");
    auto cpu = create_dynamic_ort_runtime(FOCUS_FAKE_ORT_DIR);
    RuntimeProbeResult probe = cpu->probe();
    CHECK(probe.ort_available);
    CHECK(probe.bridge_available);
    CHECK(!probe.dml_available);
    CHECK_EQ(probe.ort_version, std::string("1.20.0-fake"));
    std::string code;
    std::string message;
    CHECK(!cpu->load_model("/tmp/fake.onnx", true, &code, &message));
    CHECK_EQ(code, std::string("dml_unavailable"));
    CHECK(cpu->load_model("/tmp/fake.onnx", false, &code, &message));
    std::vector<float> input = {1.0f, -2.0f, 0.5f, 4.0f};
    std::vector<float> output;
    std::atomic<bool> cancel{false};
    CHECK(cpu->run(input, {1, 2, 2}, cancel, &output, &code, &message));
    CHECK_EQ(output.size(), input.size());
    CHECK(std::fabs(output[0] - 1.5f) < 1e-6f);
    PlacementInfo cpu_placement = cpu->placement();
    CHECK_EQ(cpu_placement.assignments.size(), static_cast<size_t>(1));
    CHECK(cpu_placement.assignments[0].accelerator == RuntimeAccel::CPU);
    CHECK_EQ(cpu_placement.evidence.size(), static_cast<size_t>(1));
    CHECK_EQ(cpu_placement.evidence[0].kind, std::string("load_succeeded"));
    // Error messages containing paths are sanitized.
    set_env("XMUSIC_FAKE_ORT_FAIL_LOAD", "1");
    CHECK(!cpu->load_model("/tmp/secret/fake.onnx", false, &code, &message));
    CHECK(FocusWorkerCore::sanitize_message(message).find("/tmp/secret") == std::string::npos);
    set_env("XMUSIC_FAKE_ORT_FAIL_LOAD", nullptr);
    cpu->unload();

    set_env("XMUSIC_FAKE_ORT_MODE", "dml");
    auto dml = create_dynamic_ort_runtime(FOCUS_FAKE_ORT_DIR);
    probe = dml->probe();
    CHECK(probe.ort_available && probe.dml_available);
    CHECK(dml->load_model("/tmp/fake.onnx", true, &code, &message));
    CHECK(dml->run(input, {4}, cancel, &output, &code, &message));
    PlacementInfo dml_placement = dml->placement();
    CHECK_EQ(dml_placement.assignments.size(), static_cast<size_t>(1));
    CHECK(dml_placement.assignments[0].accelerator == RuntimeAccel::GPU);
    CHECK_EQ(dml_placement.assignments[0].node_count, 42);
    CHECK_EQ(dml_placement.evidence.size(), static_cast<size_t>(1));
    CHECK_EQ(dml_placement.evidence[0].kind, std::string("profiler_node_assignment"));
    dml->unload();
    reset_fake_env();
}

static void test_dynamic_runtime_with_core_gpu_placement() {
    reset_fake_env();
    if (!file_readable(fake_lib_file())) return;
    set_env("XMUSIC_FAKE_ORT_MODE", "dml");
    TempModel model = make_temp_model("gpu-model-content");
    WorkerConfig cfg = make_config(model, nullptr);
    cfg.provider = WorkerProvider::DML;
    cfg.hello.artifact.sha256 = model.sha;
    CaptureSink sink;
    CaptureLog log;
    auto runtime = create_dynamic_ort_runtime(FOCUS_FAKE_ORT_DIR);
    FocusWorkerCore core(cfg, std::move(runtime), &sink, &log);
    core.start();
    CHECK(wait_for([&]() { return !sink.snapshot().empty(); }));
    Accepted accepted;
    accepted.chosen_minor = 2;
    accepted.features = {"separate", "cancel", "progress", "placement"};
    accepted.limits = Limits();
    CHECK(core.handle_frame(control_frame(accepted.to_json())));
    JsonValue load = JsonValue::make_object();
    load.set("type", JsonValue::make_string("loadModel"));
    load.set("artifactSha256", JsonValue::make_string(model.sha));
    load.set("generation", JsonValue::make_int(1));
    CHECK(core.handle_frame(control_frame(load)));
    CHECK(core.model_loaded());
    std::vector<int32_t> dims = {1, 4};
    std::vector<float> input = tensor_values(4);
    CHECK(core.handle_frame(control_frame(submit_job_json(1, model.sha, dims, 100000, 7, 1))));
    CHECK(core.handle_frame(tensor_frame(1, 0, 7, 1, dims, input)));
    CHECK(wait_for([&]() {
        return count_type(decode_all(sink.snapshot(), accepted.limits), "placementReport") == 1;
    }));
    auto frames = decode_all(sink.snapshot(), accepted.limits);
    bool saw_gpu = false;
    for (auto& f : frames) {
        if (is_control_type(f, "placementReport")) {
            const JsonValue* accel = f.control.find("requestedAccelerator");
            if (accel && accel->string_value == "GPU") saw_gpu = true;
            const JsonValue* evidence = f.control.find("evidence");
            if (evidence && evidence->is_array() && !evidence->array_value.empty()) {
                const JsonValue* kind = evidence->array_value[0].find("kind");
                CHECK(kind && kind->string_value == "profiler_node_assignment");
            }
        }
    }
    CHECK(saw_gpu);
    core.stop();
    reset_fake_env();
}

int main() {
    test_json_and_protocol_codec();
    test_handshake_and_provider_features();
    test_handshake_limits_and_no_runtime_features();
    test_path_segment_validation();
    test_model_token_path_and_load_errors();
    test_inference_roundtrip_and_placement();
    test_tensor_mismatches_and_queue_limits();
    test_cancel_running_job_and_slot_reuse();
    test_deadline_and_idle_exit();
    test_unload_and_nonfinite_output();
    test_log_redaction_and_fatal_protocol();
    test_dynamic_runtime_missing_and_bad_libraries();
    test_dynamic_runtime_cpu_and_dml();
    test_dynamic_runtime_with_core_gpu_placement();
    if (g_failures != 0) {
        std::fprintf(stderr, "focus_worker_tests: %d/%d checks failed\n", g_failures, g_checks);
        return 1;
    }
    std::fprintf(stdout, "focus_worker_tests: all %d checks passed\n", g_checks);
    return 0;
}
