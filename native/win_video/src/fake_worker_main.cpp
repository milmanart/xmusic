// Portable fake worker used by native protocol/process tests (no Media Foundation, no network).
#include "fake_frame_source.h"
#include "worker_core.h"

#include <cstdlib>
#include <cstring>
#include <iostream>
#include <string>

#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#endif

int main(int argc, char** argv) {
    xmv::WorkerOptions options;
    xmv::FakeFrameOptions fake;
    uint32_t caps = 1;
    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg.rfind("--idle-ms=", 0) == 0) {
            options.idleTimeoutMs = std::strtoull(arg.c_str() + 10, nullptr, 10);
        } else if (arg.rfind("--handshake-ms=", 0) == 0) {
            options.handshakeTimeoutMs = std::strtoull(arg.c_str() + 15, nullptr, 10);
        } else if (arg == "--no-caps") {
            caps = 0;
        } else if (arg == "--fail-open") {
            fake.honorUrlFlags = true;
        }
    }
#ifdef _WIN32
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
#endif
    std::ios::sync_with_stdio(false);
    xmv::FakeFrameSourceFactory factory(fake, caps);
    int rc = xmv::runWorker(std::cin, std::cout, factory, options);
    std::cout.flush();
    return rc;
}
