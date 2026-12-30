// xmusic-rtc-worker: isolated RTC transport worker (Windows x64 primary target, portable Linux build for tests).
// The parent supplies bounded framing over inherited stdin/stdout pipes; the worker never listens on a socket and
// never receives credentials. It terminates on explicit CLOSE, parent pipe EOF or (Windows) parent process exit.
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <memory>
#include <string>
#include <thread>

#include "protocol.h"
#include "rtc_backend.h"
#include "worker_core.h"
#include "worker_main.h"

#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#include <windows.h>
#else
#include <csignal>
#if defined(__linux__)
#include <sys/prctl.h>
#endif
#endif

namespace {

std::unique_ptr<xrtc::RtcBackend> make_selected_backend() {
#if defined(XMUSIC_HAVE_LIBDATACHANNEL)
    return xrtc::make_libdatachannel_backend();
#elif defined(XMUSIC_WIN_RTC_TEST_FAKE_BACKEND)
    return xrtc::make_fake_backend();
#else
    return xrtc::make_unavailable_backend();
#endif
}

void watch_parent_windows(unsigned long pid) {
#ifdef _WIN32
    HANDLE handle = OpenProcess(SYNCHRONIZE, FALSE, static_cast<DWORD>(pid));
    if (!handle) return;
    WaitForSingleObject(handle, INFINITE);
    CloseHandle(handle);
    ExitProcess(0);
#else
    (void)pid;
#endif
}

}  // namespace

int main(int argc, char** argv) {
#ifdef _WIN32
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
    _setmode(_fileno(stderr), _O_BINARY);
#else
    std::signal(SIGPIPE, SIG_IGN);
#endif

    unsigned long parent_pid = 0;
    for (int i = 1; i + 1 < argc; ++i) {
        if (std::strcmp(argv[i], "--parent-pid") == 0) {
            char* end = nullptr;
            const unsigned long value = std::strtoul(argv[i + 1], &end, 10);
            if (end && *end == '\0' && value > 0) parent_pid = value;
        }
    }
    if (parent_pid != 0) {
#ifdef _WIN32
        std::thread([parent_pid]() { watch_parent_windows(parent_pid); }).detach();
#elif defined(__linux__)
        // Linux parent-death signal is a belt-and-braces companion to pipe EOF in the portable build.
        prctl(PR_SET_PDEATHSIG, SIGKILL);
#endif
    }

    std::ios::sync_with_stdio(false);
    std::cin.tie(nullptr);

    xrtc::LogFn log = [](const std::string& message) {
        // Messages are constructed by WorkerCore from constants and byte counts; SDP, candidates and audio never
        // appear here.
        std::cerr << message << '\n';
    };
    return xrtc::run_worker_stream(std::cin, std::cout, make_selected_backend(), log);
}
