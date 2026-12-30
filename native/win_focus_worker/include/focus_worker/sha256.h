#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

namespace focus_worker {

// Streaming SHA-256 used to re-verify the managed model file before loading it. Returns lowercase
// hex, or an empty string on I/O failure.
std::string sha256_file_hex(const std::string& path, uint64_t max_bytes = 1024ULL * 1024ULL * 1024ULL);

}  // namespace focus_worker
