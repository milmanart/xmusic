// Minimal portable SHA-256 implementation (FIPS 180-4) used for release manifest and state validation.
#pragma once

#include <cstdint>
#include <string>

namespace xmusic {

class Sha256 {
public:
    Sha256();
    void update(const void* data, size_t length);
    void update(const std::string& data) { update(data.data(), data.size()); }
    std::string finalHex();

private:
    void transform(const uint8_t block[64]);
    uint32_t state_[8];
    uint64_t bitCount_;
    uint8_t buffer_[64];
    size_t bufferLength_;
};

std::string sha256Hex(const std::string& data);
std::string sha256Hex(const void* data, size_t length);

}  // namespace xmusic
