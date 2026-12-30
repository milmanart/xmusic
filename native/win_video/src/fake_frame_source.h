#pragma once

#include "frame_source.h"

#include <atomic>
#include <cstdint>

namespace xmv {

struct FakeFrameOptions {
    uint32_t width = 96;
    uint32_t height = 54;
    uint64_t durationMs = 4000;
    uint32_t fps = 30;
    int failAfterFrames = -1;  // < 0: never fail mid-stream
    bool honorUrlFlags = true; // ?fail=1 fails open; ?dur=<ms> overrides duration
};

class FakeFrameSource : public FrameSource {
public:
    explicit FakeFrameSource(FakeFrameOptions options = {}) : options_(options) {}

    bool open(const std::string& url, const std::string& userAgent, const std::atomic<bool>* cancel,
              VideoInfo& info, std::string& error) override;
    void close() override;
    bool seek(uint64_t ms) override;
    ReadFrameStatus readFrame(DecodedFrame& out) override;

private:
    FakeFrameOptions options_;
    bool open_ = false;
    uint64_t durationMs_ = 0;
    uint64_t frameIndex_ = 0;
    uint64_t framesRead_ = 0;
    uint32_t fps_ = 30;
};

class FakeFrameSourceFactory : public FrameSourceFactory {
public:
    explicit FakeFrameSourceFactory(FakeFrameOptions options = {}, uint32_t caps = 1)
        : options_(options), caps_(caps) {}

    std::unique_ptr<FrameSource> create() override { return std::make_unique<FakeFrameSource>(options_); }
    uint32_t capabilities() override { return caps_; }
    uint16_t backendId() const override { return 2; }

private:
    FakeFrameOptions options_;
    uint32_t caps_;
};

}  // namespace xmv
