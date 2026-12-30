#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace focus_worker {

enum class RuntimeAccel { CPU, GPU, NPU };

struct ProviderAssignmentItem {
    std::string provider;
    RuntimeAccel accelerator = RuntimeAccel::CPU;
    bool has_node_count = false;
    int64_t node_count = 0;
    bool has_node_fraction = false;
    double node_fraction = 0.0;
};

struct PlacementEvidenceItem {
    std::string kind;  // provider_available | load_succeeded | profiler_node_assignment | strict_no_cpu_fallback
    std::string detail;
};

struct PlacementInfo {
    std::vector<ProviderAssignmentItem> assignments;
    std::vector<PlacementEvidenceItem> evidence;
};

struct RuntimeProbeResult {
    bool ort_available = false;
    bool dml_available = false;
    bool bridge_available = false;
    std::string ort_version;
    std::string reason_code;
    std::string message;
};

// Narrow execution runtime used by the worker core. Production uses the dynamically loaded ORT
// adapter (create_dynamic_ort_runtime); portable tests inject a deterministic fake.
class FocusRuntime {
public:
    virtual ~FocusRuntime() = default;

    virtual RuntimeProbeResult probe() = 0;

    virtual bool load_model(const std::string& model_path, bool want_dml, std::string* error_code,
                            std::string* error_message) = 0;

    virtual bool run(const std::vector<float>& input, std::vector<int32_t> dims,
                     const std::atomic<bool>& cancel, std::vector<float>* output, std::string* error_code,
                     std::string* error_message) = 0;

    virtual PlacementInfo placement() const = 0;

    virtual void unload() = 0;

    virtual bool model_loaded() const = 0;
};

// Creates the dynamic runtime. Borrows no caller memory; the loader opens libraries lazily on
// probe()/load_model(). `runtime_dir` may be empty to use the OS loader search path.
std::unique_ptr<FocusRuntime> create_dynamic_ort_runtime(const std::string& runtime_dir);

}  // namespace focus_worker
