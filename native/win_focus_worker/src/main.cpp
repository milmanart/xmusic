// xmusic-focus-worker: isolated Windows Focus inference process.
//
// Reads bounded control/tensor frames on stdin, writes bounded frames on stdout, and exits when the
// parent pipe closes, when the parent-assigned Job Object kills the process, on fatal protocol
// errors, or after the requested idle timeout.
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <memory>
#include <string>
#include <vector>

#include "focus_worker/runtime.h"
#include "focus_worker/worker.h"

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <fcntl.h>
#include <io.h>
#include <windows.h>
#else
#include <cerrno>
#include <poll.h>
#include <unistd.h>
#endif

namespace focus_worker {
namespace {

int64_t steady_now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

class StdoutFrameSink : public FrameSink {
public:
    bool write(const std::vector<uint8_t>& frame) override {
        if (frame.empty()) return false;
        const size_t written = std::fwrite(frame.data(), 1, frame.size(), stdout);
        if (written != frame.size()) return false;
        return std::fflush(stdout) == 0;
    }
};

class StderrLogSink : public LogSink {
public:
    void log(const std::string& line) override {
        std::fprintf(stderr, "focus-worker: %s\n", line.c_str());
        std::fflush(stderr);
    }
};

enum class ReadStatus { Ok, Eof, Error };

ReadStatus read_exact(int fd, uint8_t* dst, size_t len) {
    size_t done = 0;
    while (done < len) {
#ifdef _WIN32
        const int n = _read(fd, dst + done, static_cast<unsigned int>(len - done));
        if (n < 0) return ReadStatus::Error;
        if (n == 0) return done == 0 ? ReadStatus::Eof : ReadStatus::Error;
        done += static_cast<size_t>(n);
#else
        const ssize_t n = ::read(fd, dst + done, len - done);
        if (n < 0) {
            if (errno == EINTR) continue;
            return ReadStatus::Error;
        }
        if (n == 0) return done == 0 ? ReadStatus::Eof : ReadStatus::Error;
        done += static_cast<size_t>(n);
#endif
    }
    return ReadStatus::Ok;
}

// Returns 1 when stdin is readable (data or EOF), 0 on timeout, -1 on error.
int wait_stdin_readable(int timeout_ms) {
#ifdef _WIN32
    HANDLE handle = GetStdHandle(STD_INPUT_HANDLE);
    if (handle == INVALID_HANDLE_VALUE || handle == nullptr) return -1;
    DWORD file_type = GetFileType(handle);
    if (file_type == FILE_TYPE_PIPE) {
        DWORD available = 0;
        if (!PeekNamedPipe(handle, nullptr, 0, nullptr, &available, nullptr)) return 1;
        if (available > 0) return 1;
        DWORD waited = WaitForSingleObject(handle, static_cast<DWORD>(timeout_ms));
        if (waited == WAIT_OBJECT_0) return 1;
        if (waited == WAIT_TIMEOUT) return 0;
        return 1;
    }
    DWORD waited = WaitForSingleObject(handle, static_cast<DWORD>(timeout_ms));
    if (waited == WAIT_OBJECT_0) return 1;
    if (waited == WAIT_TIMEOUT) return 0;
    return 1;
#else
    struct pollfd pfd;
    pfd.fd = STDIN_FILENO;
    pfd.events = POLLIN;
    pfd.revents = 0;
    int result = ::poll(&pfd, 1, timeout_ms);
    if (result < 0) {
        if (errno == EINTR) return 0;
        return -1;
    }
    if (result == 0) return 0;
    return 1;
#endif
}

uint32_t read_u32_be(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
}

void print_usage() {
    std::fprintf(stderr,
                 "usage: xmusic-focus-worker --nonce <n> --artifact-id <id> --artifact-version <v> "
                 "--artifact-sha256 <hex64> --model-root <managed-installed-dir> --model-file <name> "
                 "[--runtime-dir <dir>] [--provider cpu|dml|auto] [--idle-exit-ms <ms>] "
                 "[--host-clock-base-ms <ms>] [--app-build <s>] [--platform <s>] [--arch <s>] "
                 "[--runtime-abi <s>] [--model-schema <s>]\n");
}

bool parse_uint64(const std::string& text, uint64_t max_value, uint64_t* out) {
    if (text.empty()) return false;
    uint64_t value = 0;
    for (char c : text) {
        if (c < '0' || c > '9') return false;
        const uint64_t digit = static_cast<uint64_t>(c - '0');
        if (value > (max_value - digit) / 10ULL) return false;
        value = value * 10ULL + digit;
    }
    *out = value;
    return true;
}

bool parse_int64(const std::string& text, int64_t* out) {
    if (text.empty()) return false;
    bool negative = false;
    size_t i = 0;
    if (text[0] == '-') {
        negative = true;
        i = 1;
        if (text.size() == 1) return false;
    }
    uint64_t magnitude = 0;
    const uint64_t limit = negative ? (static_cast<uint64_t>(INT64_MAX) + 1ULL) : static_cast<uint64_t>(INT64_MAX);
    for (; i < text.size(); ++i) {
        const char c = text[i];
        if (c < '0' || c > '9') return false;
        const uint64_t digit = static_cast<uint64_t>(c - '0');
        if (magnitude > (limit - digit) / 10ULL) return false;
        magnitude = magnitude * 10ULL + digit;
    }
    if (negative) {
        *out = magnitude == limit ? INT64_MIN : -static_cast<int64_t>(magnitude);
    } else {
        *out = static_cast<int64_t>(magnitude);
    }
    return true;
}

bool parse_args(int argc, char** argv, WorkerConfig* config, std::string* error, bool* show_help, bool* show_version) {
    *show_help = false;
    *show_version = false;
    if (argc <= 1) {
        *show_help = true;
        return false;
    }
    WorkerConfig cfg;
    cfg.hello.app_build = "xmusic";
#ifdef _WIN32
    cfg.hello.platform = "windows";
    cfg.hello.arch = "x86_64";
#else
    cfg.hello.platform = "linux";
#if defined(__aarch64__)
    cfg.hello.arch = "arm64";
#else
    cfg.hello.arch = "x86_64";
#endif
#endif
    cfg.hello.runtime_abi = "xmusic-abi-1";
    cfg.hello.model_schema = "mdx-v1";
    cfg.hello.role = "focus-separation";
    cfg.hello.limits = Limits();
    cfg.hello.sample_layout = SampleLayout();
    int64_t host_clock_base = -1;
    for (int i = 1; i < argc; ++i) {
        const std::string arg = argv[i];
        auto need_value = [&](std::string* value) -> bool {
            if (i + 1 >= argc) {
                *error = "missing value for " + arg;
                return false;
            }
            *value = argv[++i];
            return true;
        };
        if (arg == "--help" || arg == "-h") {
            *show_help = true;
            return false;
        }
        if (arg == "--version") {
            *show_version = true;
            return true;
        }
        std::string value;
        if (arg == "--nonce") {
            if (!need_value(&value)) return false;
            cfg.hello.nonce = value;
        } else if (arg == "--artifact-id") {
            if (!need_value(&value)) return false;
            cfg.hello.artifact.id = value;
        } else if (arg == "--artifact-version") {
            if (!need_value(&value)) return false;
            cfg.hello.artifact.version = value;
        } else if (arg == "--artifact-sha256") {
            if (!need_value(&value)) return false;
            cfg.hello.artifact.sha256 = value;
        } else if (arg == "--model-root") {
            if (!need_value(&value)) return false;
            cfg.model_root = value;
        } else if (arg == "--model-file") {
            if (!need_value(&value)) return false;
            cfg.model_file_name = value;
        } else if (arg == "--runtime-dir") {
            if (!need_value(&value)) return false;
            cfg.runtime_dir = value;
        } else if (arg == "--provider") {
            if (!need_value(&value)) return false;
            if (value == "cpu") cfg.provider = WorkerProvider::CPU;
            else if (value == "dml") cfg.provider = WorkerProvider::DML;
            else if (value == "auto") cfg.provider = WorkerProvider::AUTO;
            else {
                *error = "--provider must be cpu, dml or auto";
                return false;
            }
        } else if (arg == "--idle-exit-ms") {
            if (!need_value(&value)) return false;
            uint64_t parsed = 0;
            if (!parse_uint64(value, 86400000ULL, &parsed)) {
                *error = "invalid --idle-exit-ms";
                return false;
            }
            cfg.idle_exit_ms = parsed;
        } else if (arg == "--host-clock-base-ms") {
            if (!need_value(&value)) return false;
            if (!parse_int64(value, &host_clock_base)) {
                *error = "invalid --host-clock-base-ms";
                return false;
            }
        } else if (arg == "--app-build") {
            if (!need_value(&value)) return false;
            cfg.hello.app_build = value;
        } else if (arg == "--platform") {
            if (!need_value(&value)) return false;
            cfg.hello.platform = value;
        } else if (arg == "--arch") {
            if (!need_value(&value)) return false;
            cfg.hello.arch = value;
        } else if (arg == "--runtime-abi") {
            if (!need_value(&value)) return false;
            cfg.hello.runtime_abi = value;
        } else if (arg == "--model-schema") {
            if (!need_value(&value)) return false;
            cfg.hello.model_schema = value;
        } else if (arg == "--role") {
            if (!need_value(&value)) return false;
            if (value != "focus-separation") {
                *error = "unsupported role";
                return false;
            }
        } else {
            *error = "unknown argument";
            return false;
        }
    }
    if (cfg.hello.nonce.empty() || cfg.hello.artifact.id.empty() || cfg.hello.artifact.version.empty() ||
        cfg.hello.artifact.sha256.empty() || cfg.model_root.empty() || cfg.model_file_name.empty()) {
        *error = "missing required argument";
        return false;
    }
    if (!cfg.hello.artifact.valid() || !valid_hex64(cfg.hello.artifact.sha256)) {
        *error = "invalid artifact identity";
        return false;
    }
    if (!FocusWorkerCore::valid_path_segment(cfg.model_file_name, 128)) {
        *error = "invalid model file name";
        return false;
    }
    if (cfg.hello.app_build.size() > 256 || cfg.hello.platform.size() > 64 || cfg.hello.arch.size() > 64 ||
        cfg.hello.runtime_abi.size() > 64 || cfg.hello.model_schema.size() > 64 || cfg.hello.nonce.size() > 128) {
        *error = "argument too long";
        return false;
    }
    const int64_t start_steady = steady_now_ms();
    if (host_clock_base >= 0) {
        cfg.clock_ms = [start_steady, host_clock_base]() {
            return host_clock_base + (steady_now_ms() - start_steady);
        };
    } else {
        cfg.clock_ms = steady_now_ms;
    }
    if (!cfg.hello.valid(error)) return false;
    *config = std::move(cfg);
    return true;
}

}  // namespace

int run_worker_stdio(const WorkerConfig& config) {
    StdoutFrameSink sink;
    StderrLogSink log;
    std::unique_ptr<FocusRuntime> runtime = create_dynamic_ort_runtime(config.runtime_dir);
    FocusWorkerCore core(config, std::move(runtime), &sink, &log);
    core.start();
    int exit_code = 0;
    bool clean = false;
    while (true) {
        const int64_t now = config.clock_ms ? config.clock_ms() : steady_now_ms();
        if (core.on_tick(now)) {
            clean = true;
            break;
        }
        if (core.stop_requested()) {
            exit_code = core.exit_code();
            break;
        }
        const int ready = wait_stdin_readable(50);
        if (ready == 0) continue;
        if (ready < 0) {
            clean = true;
            break;
        }
        uint8_t header[4];
        const ReadStatus header_status = read_exact(0, header, sizeof(header));
        if (header_status == ReadStatus::Eof) {
            // Parent pipe closed: shut down cleanly (also covered by kill-on-close Job Objects).
            clean = true;
            break;
        }
        if (header_status == ReadStatus::Error) {
            core.abort_with_error("transport_error", "failed to read frame header");
            exit_code = 1;
            break;
        }
        const uint32_t payload_len = read_u32_be(header);
        const Limits current_limits = core.handshake_completed() ? core.negotiated_limits() : core.hello().limits;
        const uint64_t global_max = static_cast<uint64_t>(
            std::max(current_limits.max_control_frame_bytes, current_limits.max_binary_frame_bytes));
        if (payload_len == 0 || static_cast<uint64_t>(payload_len) > global_max ||
            static_cast<uint64_t>(payload_len) > 64ULL * 1024ULL * 1024ULL) {
            core.abort_with_error("protocol_error", "frame length exceeds limit");
            exit_code = 1;
            break;
        }
        std::vector<uint8_t> bytes(4 + static_cast<size_t>(payload_len));
        std::memcpy(bytes.data(), header, 4);
        if (read_exact(0, bytes.data() + 4, payload_len) != ReadStatus::Ok) {
            core.abort_with_error("protocol_error", "truncated frame body");
            exit_code = 1;
            break;
        }
        Frame frame;
        std::string decode_error;
        const FrameStatus status = decode_frame(bytes.data(), bytes.size(), current_limits, frame, &decode_error);
        if (status != FrameStatus::Ok) {
            core.abort_with_error("protocol_error", decode_error);
            exit_code = 1;
            break;
        }
        if (!core.handle_frame(frame)) {
            exit_code = core.exit_code() == 0 ? 1 : core.exit_code();
            break;
        }
    }
    core.stop();
    core.join();
    if (exit_code == 0) exit_code = core.exit_code();
    if (clean && exit_code == 0) return 0;
    return exit_code == 0 ? 1 : exit_code;
}

}  // namespace focus_worker

int main(int argc, char** argv) {
#ifdef _WIN32
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
#endif
    using namespace focus_worker;
    WorkerConfig config;
    std::string error;
    bool show_help = false;
    bool show_version = false;
    if (!parse_args(argc, argv, &config, &error, &show_help, &show_version)) {
        if (show_help) {
            print_usage();
            return argc <= 1 ? 2 : 0;
        }
        std::fprintf(stderr, "xmusic-focus-worker: invalid arguments: %s\n",
                     FocusWorkerCore::sanitize_message(error).c_str());
        return 2;
    }
    if (show_version) {
        std::fprintf(stdout, "xmusic-focus-worker 1.0.0 protocol %d.%d\n", kProtocolMajor, kProtocolMinor);
        return 0;
    }
    return run_worker_stdio(config);
}
