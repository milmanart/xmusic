#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace xmv {

struct VideoInfo {
    uint32_t width = 0;
    uint32_t height = 0;
    uint64_t durationMs = 0;
    uint16_t backend = 0;
};

struct DecodedFrame {
    uint64_t ptsMs = 0;
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t stride = 0;
    std::vector<uint8_t> bgra;
};

enum class ReadFrameStatus {
    Frame,
    EndOfStream,
    Error,
};

/** A muted video-only frame source. Implementations never render or decode audio output. */
class FrameSource {
public:
    virtual ~FrameSource() = default;

    /** Opens url (already https-validated by the worker) and decodes only video frames. Bound by timeout/size internally. */
    virtual bool open(const std::string& url, const std::string& userAgent, const std::atomic<bool>* cancel,
                      VideoInfo& info, std::string& error) = 0;
    virtual void close() = 0;
    /** Requests the next frame with pts >= ms; returns false on failure. */
    virtual bool seek(uint64_t ms) = 0;
    virtual ReadFrameStatus readFrame(DecodedFrame& out) = 0;
};

class FrameSourceFactory {
public:
    virtual ~FrameSourceFactory() = default;
    virtual std::unique_ptr<FrameSource> create() = 0;
    /** Bitmask, see kCapVideoDecode. Honest 0 when the runtime (MF) is missing. */
    virtual uint32_t capabilities() = 0;
    virtual uint16_t backendId() const = 0;
};

}  // namespace xmv
