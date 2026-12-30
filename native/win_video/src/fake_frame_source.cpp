#include "fake_frame_source.h"

#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <thread>

namespace xmv {

namespace {

bool queryFlag(const std::string& url, const std::string& key, std::string* value) {
    size_t q = url.find('?');
    if (q == std::string::npos) return false;
    std::string query = url.substr(q + 1);
    size_t pos = 0;
    while (pos <= query.size()) {
        size_t amp = query.find('&', pos);
        if (amp == std::string::npos) amp = query.size();
        std::string part = query.substr(pos, amp - pos);
        size_t eq = part.find('=');
        if (eq != std::string::npos && part.substr(0, eq) == key) {
            if (value != nullptr) *value = part.substr(eq + 1);
            return true;
        }
        pos = amp + 1;
    }
    return false;
}

uint64_t parseU64(const std::string& s, uint64_t fallback) {
    if (s.empty()) return fallback;
    char* end = nullptr;
    unsigned long long v = std::strtoull(s.c_str(), &end, 10);
    if (end == nullptr || *end != '\0') return fallback;
    return static_cast<uint64_t>(v);
}

}  // namespace

bool FakeFrameSource::open(const std::string& url, const std::string& userAgent, const std::atomic<bool>* cancel,
                           VideoInfo& info, std::string& error) {
    close();
    if (userAgent.empty()) {
        error = "fake: empty user agent";
        return false;
    }
    if (options_.honorUrlFlags) {
        std::string flag;
        if (queryFlag(url, "fail", &flag) && flag == "1") {
            error = "fake: open failed";
            return false;
        }
        if (queryFlag(url, "dur", &flag)) {
            durationMs_ = std::clamp<uint64_t>(parseU64(flag, options_.durationMs), 1, 600000);
        } else {
            durationMs_ = options_.durationMs;
        }
        if (queryFlag(url, "cancel", &flag) && flag == "1") {
            if (cancel != nullptr) {
                // Deterministic cancellation hook for portable tests.
                error = "fake: cancelled";
                return false;
            }
        }
    } else {
        durationMs_ = options_.durationMs;
    }
    if (cancel != nullptr && cancel->load()) {
        error = "fake: cancelled";
        return false;
    }
    fps_ = std::clamp(options_.fps, 1u, 60u);
    frameIndex_ = 0;
    framesRead_ = 0;
    open_ = true;
    info.width = options_.width;
    info.height = options_.height;
    info.durationMs = durationMs_;
    info.backend = 2;
    return true;
}

void FakeFrameSource::close() {
    open_ = false;
    frameIndex_ = 0;
    framesRead_ = 0;
}

bool FakeFrameSource::seek(uint64_t ms) {
    if (!open_) return false;
    // ceil(ms * fps / 1000): first frame whose timestamp is >= ms
    frameIndex_ = (ms * fps_ + 999) / 1000;
    return true;
}

ReadFrameStatus FakeFrameSource::readFrame(DecodedFrame& out) {
    if (!open_) return ReadFrameStatus::Error;
    if (options_.failAfterFrames >= 0 && framesRead_ >= static_cast<uint64_t>(options_.failAfterFrames)) {
        return ReadFrameStatus::Error;
    }
    uint64_t pts = frameIndex_ * 1000 / fps_;
    if (pts >= durationMs_) return ReadFrameStatus::EndOfStream;

    const uint32_t w = options_.width;
    const uint32_t h = options_.height;
    out.ptsMs = pts;
    out.width = w;
    out.height = h;
    out.stride = w * 4;
    out.bgra.resize(static_cast<size_t>(out.stride) * h);
    uint32_t k = static_cast<uint32_t>(frameIndex_ & 0xff);
    for (uint32_t y = 0; y < h; ++y) {
        uint8_t* row = out.bgra.data() + static_cast<size_t>(y) * out.stride;
        for (uint32_t x = 0; x < w; ++x) {
            row[x * 4 + 0] = static_cast<uint8_t>((x * 255 / std::max(1u, w)) + k * 7);
            row[x * 4 + 1] = static_cast<uint8_t>((y * 255 / std::max(1u, h)) + k * 3);
            row[x * 4 + 2] = static_cast<uint8_t>(((x + y) * 3) + k * 11);
            row[x * 4 + 3] = 255;
        }
    }
    ++frameIndex_;
    ++framesRead_;
    return ReadFrameStatus::Frame;
}

}  // namespace xmv
