// Narrow, versioned dynamic-library ABI between the Focus worker and the approved ONNX Runtime /
// DirectML adapter. No ORT headers or binaries are vendored in this repository.
//
// The loader also dynamically opens `onnxruntime.dll` (or libonnxruntime.so in portable tests) and
// calls OrtGetApiBase() to confirm the runtime ABI before using the adapter. The adapter exports
// `xmusic_ort_bridge_get_v1` returning this table (DirectML packaging can ship it as
// `xmusic_ort_bridge.dll`; portable tests may export it from the fake runtime library itself).
#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define XMUSIC_ORT_BRIDGE_ABI_VERSION 1u

typedef struct FocusOrtPlacementAssignment {
    const char* provider;
    int32_t accelerator; /* 0 = CPU, 1 = GPU, 2 = NPU */
    int32_t has_node_count;
    int64_t node_count;
    int32_t has_node_fraction;
    double node_fraction;
} FocusOrtPlacementAssignment;

typedef struct FocusOrtPlacement {
    int32_t assignment_count;
    FocusOrtPlacementAssignment assignments[8];
    /* 0 = none, 1 = load_succeeded, 2 = provider_available, 3 = profiler_node_assignment,
       4 = strict_no_cpu_fallback */
    int32_t evidence_kind;
    const char* detail;
} FocusOrtPlacement;

typedef struct XmusicOrtBridgeApiV1 {
    uint32_t abi_version;
    uint32_t struct_size;
    int (*has_cpu_execution_provider)(void);
    int (*has_directml_provider)(void);
    const char* (*ort_version_string)(void);
    void* (*create_session)(const char* model_path, int want_dml, char* err, size_t err_len);
    void (*destroy_session)(void* session);
    int (*run)(void* session, const float* input, size_t input_count, float* output, size_t output_capacity,
               size_t* output_count, char* err, size_t err_len);
    int (*query_placement)(void* session, FocusOrtPlacement* out);
} XmusicOrtBridgeApiV1;

typedef const XmusicOrtBridgeApiV1* (*XmusicOrtBridgeGetV1Fn)(void);

#ifdef __cplusplus
}
#endif
