#pragma once

#include "frame_source.h"
#include "protocol.h"

#include <cstdint>
#include <deque>
#include <functional>
#include <istream>
#include <memory>
#include <ostream>
#include <string>
#include <vector>

namespace xmv {

using WorkerClock = std::function<uint64_t()>;

uint64_t steadyNowMs();

struct WorkerOptions {
    uint64_t idleTimeoutMs = 600000;
    uint64_t handshakeTimeoutMs = 5000;
};

/** Small bounded drop-oldest queue (portable tests / frame channel policy). */
template <typename T>
class BoundedQueue {
public:
    explicit BoundedQueue(size_t capacity) : capacity_(capacity == 0 ? 1 : capacity) {}

    bool push(T item) {
        bool dropped = false;
        if (items_.size() >= capacity_) {
            items_.pop_front();
            ++dropped_;
            dropped = true;
        }
        items_.push_back(std::move(item));
        return dropped;
    }
    bool pop(T& out) {
        if (items_.empty()) return false;
        out = std::move(items_.front());
        items_.pop_front();
        return true;
    }
    size_t size() const { return items_.size(); }
    size_t capacity() const { return capacity_; }
    uint64_t dropped() const { return dropped_; }
    bool empty() const { return items_.empty(); }

private:
    size_t capacity_;
    std::deque<T> items_;
    uint64_t dropped_ = 0;
};

enum class PumpStatus {
    Idle,
    Frame,
    Ended,
    Error,
    Closed,
};

struct PumpResult {
    PumpStatus status = PumpStatus::Closed;
    uint64_t waitMs = 50;
    std::string error;
};

/**
 * Deterministic video playback state machine driven by an injectable clock:
 * opens a muted video-only source, stays paused until play, paces decoded frames against the media clock,
 * emits one frame after open/seek while paused, and numbers frames with a seek epoch.
 */
class WorkerSession {
public:
    WorkerSession() = default;

    bool open(FrameSourceFactory& factory, const std::string& url, const std::string& userAgent,
              const std::atomic<bool>* cancel, uint64_t nowMs, VideoInfo& info, int32_t& errCode,
              std::string& errMsg);
    void close();
    void play(uint64_t nowMs);
    void pause(uint64_t nowMs);
    bool seek(int64_t ms, uint64_t nowMs);
    bool setRate(int32_t milli, uint64_t nowMs);
    PumpResult pump(uint64_t nowMs, DecodedFrame& out);
    bool isOpen() const { return open_; }
    bool playing() const { return playing_; }
    uint32_t epoch() const { return epoch_; }
    bool sourceOwned() const { return source_ != nullptr; }

private:
    double positionAt(uint64_t nowMs) const;

    std::unique_ptr<FrameSource> source_;
    bool open_ = false;
    bool playing_ = false;
    bool eof_ = false;
    bool endedSent_ = false;
    bool needFrame_ = false;
    bool hasPending_ = false;
    uint32_t epoch_ = 0;
    double rate_ = 1.0;
    double baseMediaMs_ = 0.0;
    uint64_t baseWallMs_ = 0;
    DecodedFrame pending_;
};

/** Runs the bounded worker protocol on blocking streams until close, EOF, protocol violation or idle timeout. */
int runWorker(std::istream& in, std::ostream& out, FrameSourceFactory& factory, const WorkerOptions& options,
              WorkerClock clock = steadyNowMs);

}  // namespace xmv
