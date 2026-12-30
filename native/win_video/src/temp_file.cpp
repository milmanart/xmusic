#include "temp_file.h"

#include <atomic>
#include <chrono>
#include <cstdio>
#include <filesystem>
#include <fstream>

namespace xmv {

namespace {
std::atomic<uint64_t> gTempCounter{0};
}

OwnedTempFile::~OwnedTempFile() { cleanup(); }

OwnedTempFile::OwnedTempFile(OwnedTempFile&& other) noexcept
    : path_(std::move(other.path_)), active_(other.active_) {
    other.active_ = false;
    other.path_.clear();
}

OwnedTempFile& OwnedTempFile::operator=(OwnedTempFile&& other) noexcept {
    if (this != &other) {
        cleanup();
        path_ = std::move(other.path_);
        active_ = other.active_;
        other.active_ = false;
        other.path_.clear();
    }
    return *this;
}

bool OwnedTempFile::create(const std::string& prefix, std::string& error) {
    cleanup();
    std::error_code ec;
    std::filesystem::path dir = std::filesystem::temp_directory_path(ec);
    if (ec) {
        error = "temp directory unavailable";
        return false;
    }
    uint64_t seq = gTempCounter.fetch_add(1) + 1;
    auto stamp = static_cast<uint64_t>(std::chrono::steady_clock::now().time_since_epoch().count());
    for (int attempt = 0; attempt < 8; ++attempt) {
        std::filesystem::path candidate =
            dir / (prefix + "-" + std::to_string(stamp) + "-" + std::to_string(seq) + "-" + std::to_string(attempt) + ".tmp");
        std::ofstream out(candidate, std::ios::binary | std::ios::trunc);
        if (!out.good()) continue;
        out.close();
        path_ = candidate.string();
        active_ = true;
        return true;
    }
    error = "could not create temp file";
    return false;
}

bool OwnedTempFile::writeBytes(const void* data, size_t len) {
    if (!active_ || data == nullptr) return false;
    std::ofstream out(path_, std::ios::binary | std::ios::app);
    if (!out.good()) return false;
    out.write(reinterpret_cast<const char*>(data), static_cast<std::streamsize>(len));
    return out.good();
}

bool OwnedTempFile::cleanup() {
    if (!active_) return true;
    std::error_code ec;
    std::filesystem::remove(path_, ec);
    active_ = false;
    path_.clear();
    return !ec;
}

bool writeOwnedTempFile(OwnedTempFile& file, const std::string& prefix, const void* data, size_t len,
                        std::string& error) {
    if (!file.create(prefix, error)) return false;
    if (!file.writeBytes(data, len)) {
        error = "temp write failed";
        file.cleanup();
        return false;
    }
    return true;
}

}  // namespace xmv
