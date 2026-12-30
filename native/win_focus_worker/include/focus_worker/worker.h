#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "focus_worker/protocol.h"
#include "focus_worker/runtime.h"

namespace focus_worker {

enum class WorkerProvider { CPU, DML, AUTO };

struct WorkerConfig {
    Hello hello;
    WorkerProvider provider = WorkerProvider::AUTO;
    std::string runtime_dir;
    std::string model_root;
    std::string model_file_name;
    uint64_t idle_exit_ms = 0;  // 0 disables idle exit; Kotlin launches long-lived workers with 300000
    std::function<int64_t()> clock_ms;  // host monotonic millisecond clock (same domain as deadlines)
};

class FrameSink {
public:
    virtual ~FrameSink() = default;
    virtual bool write(const std::vector<uint8_t>& frame) = 0;
};

class LogSink {
public:
    virtual ~LogSink() = default;
    virtual void log(const std::string& line) = 0;
};

class FocusWorkerCore {
public:
    FocusWorkerCore(WorkerConfig config, std::unique_ptr<FocusRuntime> runtime, FrameSink* sink, LogSink* log);
    ~FocusWorkerCore();

    FocusWorkerCore(const FocusWorkerCore&) = delete;
    FocusWorkerCore& operator=(const FocusWorkerCore&) = delete;

    // Emits Hello and starts the inference thread. Must be called once.
    void start();

    // Handles one decoded frame. Returns false on fatal protocol/state error.
    bool handle_frame(const Frame& frame);

    // Periodic timer for deadlines and optional idle exit. Returns true when the worker should exit.
    bool on_tick(int64_t now_ms);

    // Requests shutdown, unloads the runtime and joins the inference thread.
    void stop();
    void join();
    void abort_with_error(const std::string& code, const std::string& message);

    bool stop_requested() const;
    int exit_code() const;
    bool model_loaded() const;
    bool handshake_completed() const;
    const Hello& hello() const { return config_.hello; }
    Limits negotiated_limits() const;

    static bool valid_path_segment(const std::string& value, size_t max_len);
    static std::string sanitize_message(const std::string& raw);

private:
    struct Job {
        int64_t request_id = 0;
        std::string session_id;
        int64_t track_epoch = 0;
        int64_t generation = 0;
        int64_t deadline_mono_ms = 0;
        int64_t sample_start = 0;
        int32_t sample_count = 0;
        std::vector<int32_t> expected_dims;
        std::string artifact_sha256;
        int32_t slot = -1;
        bool input_ready = false;
        bool started = false;
        bool removed = false;
        bool deadline_notified = false;
        int64_t sequence = 0;
        std::vector<float> input;
        std::atomic<bool> cancel{false};
    };

    void job_thread_main();
    bool handle_control(const JsonValue& control);
    bool handle_accepted(const JsonValue& control);
    bool handle_submit_job(const JsonValue& control);
    bool handle_tensor(const TensorFrame& tensor);
    bool handle_cancel_job(const JsonValue& control);
    bool handle_load_model(const JsonValue& control);
    bool handle_unload_model(const JsonValue& control);
    bool handle_heartbeat(const JsonValue& control);

    bool resolve_model_path(const std::string& artifact_sha256, std::string* path, std::string* code,
                            std::string* message) const;
    bool ensure_model_loaded(int64_t generation, std::string* code, std::string* message);
    void remove_job_locked(const std::shared_ptr<Job>& job);
    void emit_error(bool has_request_id, int64_t request_id, const std::string& code, const std::string& message);
    void emit_control(const JsonValue& control);
    void emit_progress_and_result(const std::shared_ptr<Job>& job, const std::vector<float>& output,
                                  const PlacementInfo& placement);
    JsonValue placement_report_json(const std::shared_ptr<Job>& job, const PlacementInfo& placement) const;
    void log_event(const std::string& event, const std::string& detail = "");
    void fail_fatal(const std::string& code, const std::string& message);

    WorkerConfig config_;
    std::unique_ptr<FocusRuntime> runtime_;
    FrameSink* sink_;
    LogSink* log_;
    Limits limits_;
    RuntimeProbeResult probe_;

    mutable std::mutex state_mutex_;
    std::mutex output_mutex_;
    std::mutex runtime_mutex_;
    mutable std::mutex limits_mutex_;
    std::condition_variable job_cv_;

    std::thread job_thread_;
    bool started_ = false;
    bool handshaking_ = true;
    bool handshake_done_ = false;
    bool stopping_ = false;
    bool exiting_ = false;
    int exit_code_ = 0;
    std::atomic<bool> placement_feature_{false};
    Limits negotiated_limits_;
    Hello hello_;

    bool model_loaded_ = false;
    int64_t model_generation_ = 0;
    std::map<int64_t, std::shared_ptr<Job>> jobs_;
    std::vector<bool> slot_used_;
    int64_t last_activity_ms_ = 0;
};

// Runs the stdio protocol loop (used by main and portable integration tests may reuse it with
// custom descriptors via FocusWorkerCore directly).
int run_worker_stdio(const WorkerConfig& config);

}  // namespace focus_worker
