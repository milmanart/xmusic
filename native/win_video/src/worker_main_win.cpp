// Windows production worker entry point (xmusic-video-worker.exe).
// All Media Foundation / WinHTTP / COM imports are resolved dynamically so a missing runtime
// cannot prevent the executable from starting and reporting honest unavailability.
#include "worker_core.h"
#include "win_mf_backend.h"

#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <io.h>
#include <iostream>
#include <string>

int main(int argc, char** argv) {
    xmv::WorkerOptions options;
    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg.rfind("--idle-ms=", 0) == 0) {
            options.idleTimeoutMs = std::strtoull(arg.c_str() + 10, nullptr, 10);
        } else if (arg.rfind("--handshake-ms=", 0) == 0) {
            options.handshakeTimeoutMs = std::strtoull(arg.c_str() + 15, nullptr, 10);
        } else if (arg == "--probe") {
            // Probe mode only answers HELLO with capability bits; the client closes right after.
            options.idleTimeoutMs = 2000;
        }
    }
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
    std::ios::sync_with_stdio(false);
    xmv::WindowsFrameSourceFactory factory;
    int rc = xmv::runWorker(std::cin, std::cout, factory, options);
    std::cout.flush();
    return rc;
}
