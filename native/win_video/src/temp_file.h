#pragma once

#include <string>

namespace xmv {

/** RAII-owned temporary file (portable tests and non-Windows helpers); never logs its path. */
class OwnedTempFile {
public:
    OwnedTempFile() = default;
    ~OwnedTempFile();
    OwnedTempFile(const OwnedTempFile&) = delete;
    OwnedTempFile& operator=(const OwnedTempFile&) = delete;
    OwnedTempFile(OwnedTempFile&& other) noexcept;
    OwnedTempFile& operator=(OwnedTempFile&& other) noexcept;

    bool create(const std::string& prefix, std::string& error);
    bool writeBytes(const void* data, size_t len);
    bool cleanup();
    bool active() const { return active_; }
    const std::string& path() const { return path_; }

private:
    std::string path_;
    bool active_ = false;
};

/** Writes a small file to a temp path through OwnedTempFile; portable tests only. */
bool writeOwnedTempFile(OwnedTempFile& file, const std::string& prefix, const void* data, size_t len,
                        std::string& error);

}  // namespace xmv
