// Portable fake ONNX Runtime + bridge dynamic library used by native tests on Linux and Windows.
// Exports OrtGetApiBase (shape of the real C API base struct) plus the narrow xmusic bridge symbol.
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include "focus_worker/ort_bridge_abi.h"

#ifdef _WIN32
#define XMUSIC_EXPORT __declspec(dllexport)
#else
#define XMUSIC_EXPORT __attribute__((visibility("default")))
#endif

namespace {

struct FakeOrtApi {
    int marker;
};

struct FakeOrtApiBase {
    const FakeOrtApi* (*GetApi)(uint32_t version);
    const char* (*GetVersionString)(void);
};

const FakeOrtApi* fake_get_api(uint32_t version) {
    static FakeOrtApi api = {1};
    const char* mode = std::getenv("XMUSIC_FAKE_ORT_MODE");
    if (mode && std::strcmp(mode, "bad_api") == 0) return nullptr;
    if (version != 16) return nullptr;
    return &api;
}

const char* fake_version_string(void) { return "1.20.0-fake"; }

bool mode_is(const char* expected) {
    const char* mode = std::getenv("XMUSIC_FAKE_ORT_MODE");
    return mode && std::strcmp(mode, expected) == 0;
}

int has_cpu(void) { return mode_is("no_cpu") ? 0 : 1; }
int has_dml(void) { return mode_is("cpu") ? 0 : 1; }

void copy_error(char* err, size_t err_len, const std::string& message) {
    if (!err || err_len == 0) return;
    std::snprintf(err, err_len, "%s", message.c_str());
}

struct FakeSession {
    bool dml;
};

void* create_session(const char* model_path, int want_dml, char* err, size_t err_len) {
    if (want_dml && !has_dml()) {
        copy_error(err, err_len, std::string("DirectML unavailable for ") + (model_path ? model_path : ""));
        return nullptr;
    }
    if (std::getenv("XMUSIC_FAKE_ORT_FAIL_LOAD")) {
        copy_error(err, err_len, std::string("failed to open ") + (model_path ? model_path : "") + " reason=bad");
        return nullptr;
    }
    auto* session = new FakeSession();
    session->dml = want_dml != 0;
    return session;
}

void destroy_session(void* session) { delete static_cast<FakeSession*>(session); }

int run(void* session_raw, const float* input, size_t input_count, float* output, size_t output_capacity,
        size_t* output_count, char* err, size_t err_len) {
    if (!session_raw || !input || !output || !output_count || output_capacity < input_count) {
        copy_error(err, err_len, "invalid fake run arguments");
        return 0;
    }
    auto* session = static_cast<FakeSession*>(session_raw);
    if (std::getenv("XMUSIC_FAKE_ORT_RUN_FAIL")) {
        copy_error(err, err_len, "fake inference failure");
        return 0;
    }
    const bool nonfinite = std::getenv("XMUSIC_FAKE_ORT_NONFINITE") != nullptr;
    for (size_t i = 0; i < input_count; ++i) {
        if (nonfinite && i == 0) {
            output[i] = std::nanf("");
        } else if (std::getenv("XMUSIC_FAKE_ORT_ECHO")) {
            output[i] = input[i];
        } else {
            output[i] = input[i] * 0.5f + 1.0f;
        }
    }
    *output_count = input_count;
    (void)session;
    return 1;
}

int query_placement(void* session_raw, FocusOrtPlacement* out) {
    if (!session_raw || !out) return 0;
    auto* session = static_cast<FakeSession*>(session_raw);
    std::memset(out, 0, sizeof(*out));
    out->assignment_count = 1;
    if (session->dml) {
        out->assignments[0].provider = "DmlExecutionProvider";
        out->assignments[0].accelerator = 1;
        out->assignments[0].has_node_count = 1;
        out->assignments[0].node_count = 42;
        out->evidence_kind = 3;  // profiler_node_assignment
        out->detail = "fake profiler node assignment";
    } else {
        out->assignments[0].provider = "CPUExecutionProvider";
        out->assignments[0].accelerator = 0;
        out->evidence_kind = 1;  // load_succeeded
        out->detail = "fake CPU session";
    }
    return 1;
}

const XmusicOrtBridgeApiV1 kBridge = {
    /*abi_version=*/1u,
    /*struct_size=*/static_cast<uint32_t>(sizeof(XmusicOrtBridgeApiV1)),
    /*has_cpu_execution_provider=*/has_cpu,
    /*has_directml_provider=*/has_dml,
    /*ort_version_string=*/fake_version_string,
    /*create_session=*/create_session,
    /*destroy_session=*/destroy_session,
    /*run=*/run,
    /*query_placement=*/query_placement,
};

const XmusicOrtBridgeApiV1 kBadAbiBridge = {
    /*abi_version=*/999u,
    /*struct_size=*/static_cast<uint32_t>(sizeof(XmusicOrtBridgeApiV1)),
    has_cpu,
    has_dml,
    fake_version_string,
    create_session,
    destroy_session,
    run,
    query_placement,
};

}  // namespace

extern "C" {

XMUSIC_EXPORT const FakeOrtApiBase* OrtGetApiBase(void) {
    static const FakeOrtApiBase base = {fake_get_api, fake_version_string};
    return &base;
}

XMUSIC_EXPORT const XmusicOrtBridgeApiV1* xmusic_ort_bridge_get_v1(void) {
    if (mode_is("bad_abi")) return &kBadAbiBridge;
    if (mode_is("missing_bridge")) return nullptr;
    return &kBridge;
}

}
