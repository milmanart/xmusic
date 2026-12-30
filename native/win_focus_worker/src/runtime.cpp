#include "focus_worker/runtime.h"

#include <cstddef>
#include <cstring>
#include <mutex>

#include "focus_worker/ort_bridge_abi.h"

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#else
#include <dlfcn.h>
#endif

namespace focus_worker {

namespace {

constexpr uint32_t kOrtApiVersion = 16;

struct OrtApiStub;
struct OrtApiBaseStub {
    const OrtApiStub* (*GetApi)(uint32_t version);
    const char* (*GetVersionString)(void);
};
using OrtGetApiBaseFn = const OrtApiBaseStub* (*)(void);
using XmusicOrtBridgeGetV1 = const XmusicOrtBridgeApiV1* (*)(void);

class DynamicLibrary {
public:
    DynamicLibrary() = default;
    ~DynamicLibrary() { close(); }
    DynamicLibrary(const DynamicLibrary&) = delete;
    DynamicLibrary& operator=(const DynamicLibrary&) = delete;

    bool open(const std::string& path, std::string* error) {
        close();
        if (path.empty()) {
            if (error) *error = "empty library path";
            return false;
        }
#ifdef _WIN32
        HMODULE module = LoadLibraryA(path.c_str());
        if (!module) {
            if (error) *error = "LoadLibrary failed";
            return false;
        }
        handle_ = static_cast<void*>(module);
#else
        void* handle = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!handle) {
            if (error) *error = "dlopen failed";
            return false;
        }
        handle_ = handle;
#endif
        return true;
    }

    void* resolve(const char* name) const {
        if (!handle_) return nullptr;
#ifdef _WIN32
        FARPROC proc = GetProcAddress(static_cast<HMODULE>(handle_), name);
        return reinterpret_cast<void*>(proc);
#else
        return dlsym(handle_, name);
#endif
    }

    void close() {
        if (!handle_) return;
#ifdef _WIN32
        FreeLibrary(static_cast<HMODULE>(handle_));
#else
        dlclose(handle_);
#endif
        handle_ = nullptr;
    }

    bool is_open() const { return handle_ != nullptr; }

private:
    void* handle_ = nullptr;
};

std::string join_path(const std::string& dir, const char* file) {
    if (dir.empty()) return std::string(file);
    const char last = dir.back();
    if (last == '/' || last == '\\') return dir + file;
#ifdef _WIN32
    return dir + "\\" + file;
#else
    return dir + "/" + file;
#endif
}

std::string sanitize_text(const char* data, size_t max_len) {
    if (!data) return "";
    std::string out;
    for (size_t i = 0; i < max_len && data[i] != '\0'; ++i) {
        const unsigned char c = static_cast<unsigned char>(data[i]);
        if (c >= 0x20 && c < 0x7f) {
            out.push_back(static_cast<char>(c));
        } else {
            out.push_back('?');
        }
        if (out.size() >= 256) break;
    }
    return out;
}

RuntimeAccel map_accel(int32_t accel) {
    if (accel == 1) return RuntimeAccel::GPU;
    if (accel == 2) return RuntimeAccel::NPU;
    return RuntimeAccel::CPU;
}

std::string evidence_kind_name(int32_t kind) {
    switch (kind) {
        case 3: return "profiler_node_assignment";
        case 4: return "strict_no_cpu_fallback";
        case 2: return "provider_available";
        case 1: return "load_succeeded";
        default: return "";
    }
}

class DynamicOrtRuntime : public FocusRuntime {
public:
    explicit DynamicOrtRuntime(std::string runtime_dir) : runtime_dir_(std::move(runtime_dir)) {}
    ~DynamicOrtRuntime() override { unload(); }

    RuntimeProbeResult probe() override {
        std::lock_guard<std::mutex> lock(mutex_);
        return probe_locked();
    }

    bool load_model(const std::string& model_path, bool want_dml, std::string* error_code,
                    std::string* error_message) override {
        std::lock_guard<std::mutex> lock(mutex_);
        RuntimeProbeResult probe_result = probe_locked();
        if (!probe_result.ort_available || !bridge_api_) {
            if (error_code) *error_code = probe_result.reason_code.empty() ? "runtime_unavailable" : probe_result.reason_code;
            if (error_message) *error_message = probe_result.message.empty() ? "ONNX Runtime bridge is unavailable" : probe_result.message;
            return false;
        }
        if (want_dml && !probe_result.dml_available) {
            if (error_code) *error_code = "dml_unavailable";
            if (error_message) *error_message = "DirectML execution provider is not available";
            return false;
        }
        if (model_path.empty()) {
            if (error_code) *error_code = "model_load_failed";
            if (error_message) *error_message = "model path is empty";
            return false;
        }
        unload_locked();
        char error_buf[256] = {};
        void* session = bridge_api_->create_session(model_path.c_str(), want_dml ? 1 : 0, error_buf, sizeof(error_buf));
        if (!session) {
            if (error_code) *error_code = "model_load_failed";
            if (error_message) {
                std::string msg = sanitize_text(error_buf, sizeof(error_buf));
                *error_message = msg.empty() ? "ONNX Runtime session creation failed" : msg;
            }
            return false;
        }
        session_ = session;
        want_dml_ = want_dml;
        default_placement_.assignments.clear();
        default_placement_.evidence.clear();
        default_placement_.evidence.push_back({"load_succeeded", "ONNX Runtime session loaded"});
        if (want_dml) {
            default_placement_.evidence.push_back({"provider_available", "DirectML execution provider requested"});
        } else {
            ProviderAssignmentItem cpu;
            cpu.provider = "CPUExecutionProvider";
            cpu.accelerator = RuntimeAccel::CPU;
            default_placement_.assignments.push_back(cpu);
        }
        placement_ = default_placement_;
        query_placement_locked();
        return true;
    }

    bool run(const std::vector<float>& input, std::vector<int32_t> dims, const std::atomic<bool>& cancel,
             std::vector<float>* output, std::string* error_code, std::string* error_message) override {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!session_ || !bridge_api_) {
            if (error_code) *error_code = "model_not_loaded";
            if (error_message) *error_message = "no model session is loaded";
            return false;
        }
        if (cancel.load(std::memory_order_relaxed)) {
            if (error_code) *error_code = "cancelled";
            if (error_message) *error_message = "job cancelled";
            return false;
        }
        int64_t elements = 1;
        for (int32_t dim : dims) {
            if (dim <= 0) {
                if (error_code) *error_code = "invalid_input";
                if (error_message) *error_message = "invalid tensor dimensions";
                return false;
            }
            if (elements > 2147483647LL / dim) {
                if (error_code) *error_code = "overflow";
                if (error_message) *error_message = "tensor dimensions overflow";
                return false;
            }
            elements *= dim;
        }
        if (static_cast<int64_t>(input.size()) != elements) {
            if (error_code) *error_code = "invalid_input";
            if (error_message) *error_message = "input size does not match dimensions";
            return false;
        }
        if (!output) {
            if (error_code) *error_code = "invalid_output";
            if (error_message) *error_message = "missing output buffer";
            return false;
        }
        output->assign(static_cast<size_t>(elements), 0.0f);
        char error_buf[256] = {};
        size_t out_count = 0;
        const int ok = bridge_api_->run(session_, input.data(), input.size(), output->data(), output->size(),
                                        &out_count, error_buf, sizeof(error_buf));
        if (cancel.load(std::memory_order_relaxed)) {
            if (error_code) *error_code = "cancelled";
            if (error_message) *error_message = "job cancelled";
            return false;
        }
        if (!ok || out_count != output->size()) {
            if (error_code) *error_code = "run_failed";
            if (error_message) {
                std::string msg = sanitize_text(error_buf, sizeof(error_buf));
                *error_message = msg.empty() ? "ONNX Runtime inference failed" : msg;
            }
            return false;
        }
        query_placement_locked();
        return true;
    }

    PlacementInfo placement() const override {
        std::lock_guard<std::mutex> lock(mutex_);
        return placement_;
    }

    void unload() override {
        std::lock_guard<std::mutex> lock(mutex_);
        unload_locked();
    }

    bool model_loaded() const override {
        std::lock_guard<std::mutex> lock(mutex_);
        return session_ != nullptr;
    }

private:
    void unload_locked() {
        if (session_ && bridge_api_ && bridge_api_->destroy_session) {
            bridge_api_->destroy_session(session_);
        }
        session_ = nullptr;
        placement_ = PlacementInfo();
        default_placement_ = PlacementInfo();
    }

    void query_placement_locked() {
        if (!session_ || !bridge_api_ || !bridge_api_->query_placement) return;
        FocusOrtPlacement raw;
        std::memset(&raw, 0, sizeof(raw));
        if (!bridge_api_->query_placement(session_, &raw)) return;
        if (raw.assignment_count < 0 || raw.assignment_count > 8) return;
        PlacementInfo info;
        for (int32_t i = 0; i < raw.assignment_count; ++i) {
            const FocusOrtPlacementAssignment& a = raw.assignments[i];
            ProviderAssignmentItem item;
            item.provider = a.provider ? sanitize_text(a.provider, 128) : "unknown";
            item.accelerator = map_accel(a.accelerator);
            if (a.has_node_count && a.node_count >= 0) {
                item.has_node_count = true;
                item.node_count = a.node_count;
            }
            if (a.has_node_fraction && a.node_fraction >= 0.0 && a.node_fraction <= 1.0) {
                item.has_node_fraction = true;
                item.node_fraction = a.node_fraction;
            }
            info.assignments.push_back(std::move(item));
        }
        const std::string evidence_kind = evidence_kind_name(raw.evidence_kind);
        if (!evidence_kind.empty()) {
            info.evidence.push_back({evidence_kind, raw.detail ? sanitize_text(raw.detail, 256) : ""});
        }
        if (!info.assignments.empty() || !info.evidence.empty()) {
            // Keep the load evidence only when the bridge reported placement evidence of its own.
            placement_ = std::move(info);
        }
    }

    RuntimeProbeResult probe_locked() {
        if (probed_) return probe_result_;
        probed_ = true;
        RuntimeProbeResult result;
#ifdef _WIN32
        const char* ort_name = "onnxruntime.dll";
        const char* bridge_name = "xmusic_ort_bridge.dll";
#else
        const char* ort_name = "libonnxruntime.so";
        const char* bridge_name = "libxmusic_ort_bridge.so";
#endif
        const std::string ort_path = join_path(runtime_dir_, ort_name);
        std::string open_error;
        if (!ort_library_.open(ort_path, &open_error)) {
            result.reason_code = "runtime_missing";
            result.message = "ONNX Runtime library not found";
            probe_result_ = result;
            return probe_result_;
        }
        void* get_base_sym = ort_library_.resolve("OrtGetApiBase");
        if (!get_base_sym) {
            result.reason_code = "abi_incompatible";
            result.message = "ONNX Runtime library does not export OrtGetApiBase";
            probe_result_ = result;
            return probe_result_;
        }
        auto get_base = reinterpret_cast<OrtGetApiBaseFn>(get_base_sym);
        const OrtApiBaseStub* base = get_base();
        if (!base || !base->GetApi || !base->GetVersionString) {
            result.reason_code = "abi_incompatible";
            result.message = "ONNX Runtime API base is invalid";
            probe_result_ = result;
            return probe_result_;
        }
        const OrtApiStub* api = base->GetApi(kOrtApiVersion);
        const char* version = base->GetVersionString();
        if (!api || !version || version[0] == '\0') {
            result.reason_code = "abi_incompatible";
            result.message = "ONNX Runtime API version is incompatible";
            probe_result_ = result;
            return probe_result_;
        }
        result.ort_version = sanitize_text(version, 64);
        result.ort_available = true;

        const std::string bridge_path = join_path(runtime_dir_, bridge_name);
        bool bridge_open = bridge_library_.open(bridge_path, &open_error);
        void* get_bridge_sym = bridge_open ? bridge_library_.resolve("xmusic_ort_bridge_get_v1") : nullptr;
        if (!get_bridge_sym) get_bridge_sym = ort_library_.resolve("xmusic_ort_bridge_get_v1");
        if (!get_bridge_sym) {
            result.bridge_available = false;
            result.reason_code = "ort_bridge_missing";
            result.message = "approved ONNX Runtime bridge ABI is not available";
            probe_result_ = result;
            return probe_result_;
        }
        auto get_bridge = reinterpret_cast<XmusicOrtBridgeGetV1>(get_bridge_sym);
        const XmusicOrtBridgeApiV1* bridge = get_bridge();
        const size_t required_size = offsetof(XmusicOrtBridgeApiV1, query_placement) + sizeof(void*);
        if (!bridge || bridge->abi_version != XMUSIC_ORT_BRIDGE_ABI_VERSION || bridge->struct_size < required_size ||
            !bridge->has_cpu_execution_provider || !bridge->has_directml_provider || !bridge->create_session ||
            !bridge->destroy_session || !bridge->run) {
            result.reason_code = "abi_incompatible";
            result.message = "ONNX Runtime bridge ABI is incompatible";
            result.ort_available = false;
            probe_result_ = result;
            return probe_result_;
        }
        bridge_api_ = bridge;
        result.bridge_available = true;
        const char* bridge_version = bridge->ort_version_string ? bridge->ort_version_string() : nullptr;
        if (bridge_version && bridge_version[0] != '\0') {
            result.ort_version = sanitize_text(bridge_version, 64);
        }
        const int has_cpu = bridge->has_cpu_execution_provider();
        const int has_dml = bridge->has_directml_provider();
        result.ort_available = has_cpu != 0;
        result.dml_available = has_cpu != 0 && has_dml != 0;
        if (!result.ort_available) {
            result.reason_code = "cpu_provider_unavailable";
            result.message = "ONNX Runtime CPU execution provider is not available";
        } else {
            result.reason_code = "";
            result.message = "";
            result.dml_available ? result.message = "ORT CPU + DirectML providers available"
                                 : result.message = "ORT CPU provider available; DirectML provider absent";
        }
        probe_result_ = result;
        return probe_result_;
    }

    std::string runtime_dir_;
    mutable std::mutex mutex_;
    DynamicLibrary ort_library_;
    DynamicLibrary bridge_library_;
    const XmusicOrtBridgeApiV1* bridge_api_ = nullptr;
    void* session_ = nullptr;
    bool want_dml_ = false;
    PlacementInfo placement_;
    PlacementInfo default_placement_;
    RuntimeProbeResult probe_result_;
    bool probed_ = false;
};

}  // namespace

std::unique_ptr<FocusRuntime> create_dynamic_ort_runtime(const std::string& runtime_dir) {
    return std::unique_ptr<FocusRuntime>(new DynamicOrtRuntime(runtime_dir));
}

}  // namespace focus_worker
