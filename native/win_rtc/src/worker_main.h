// Framed stdio loop for the RTC worker. Exposed separately from main.cpp so portable tests can drive it with
// stream buffers, a fake backend and EOF termination.
#pragma once

#include <istream>
#include <memory>
#include <ostream>

#include "rtc_backend.h"
#include "worker_core.h"

namespace xrtc {

// Reads bounded frames from `in`, writes bounded frames to `out`, polls the backend for buffer updates and exits
// when the input reaches EOF, a CLOSE/ERROR frame terminates the session, or the backend fails.
int run_worker_stream(std::istream& in, std::ostream& out, std::unique_ptr<RtcBackend> backend, LogFn log = {});

}  // namespace xrtc
