#include "worker_core.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <thread>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#else
#include <poll.h>
#include <unistd.h>
#endif

namespace xmv {

uint64_t steadyNowMs() {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

bool WorkerSession::open(FrameSourceFactory& factory, const std::string& url, const std::string& userAgent,
                         const std::atomic<bool>* cancel, uint64_t nowMs, VideoInfo& info, int32_t& errCode,
                         std::string& errMsg) {
    close();
    errCode = kErrNone;
    errMsg.clear();
    std::unique_ptr<FrameSource> source = factory.create();
    if (!source) {
        errCode = kErrBackendUnavailable;
        errMsg = "video backend unavailable";
        return false;
    }
    if ((factory.capabilities() & kCapVideoDecode) == 0) {
        errCode = kErrBackendUnavailable;
        errMsg = "video decode unavailable";
        return false;
    }
    VideoInfo opened;
    std::string error;
    if (!source->open(url, userAgent, cancel, opened, error)) {
        bool cancelled = cancel != nullptr && cancel->load();
        errCode = cancelled ? kErrCancelled : kErrOpenFailed;
        errMsg = redactLogLine(error.empty() ? "open failed" : error);
        source->close();
        return false;
    }
    if (opened.width == 0 || opened.height == 0 || opened.width > kMaxFrameDimension ||
        opened.height > kMaxFrameDimension) {
        errCode = kErrOpenFailed;
        errMsg = "invalid video dimensions";
        source->close();
        return false;
    }
    source_ = std::move(source);
    open_ = true;
    playing_ = false;
    eof_ = false;
    endedSent_ = false;
    needFrame_ = true;
    hasPending_ = false;
    epoch_ = 0;
    rate_ = 1.0;
    baseMediaMs_ = 0.0;
    baseWallMs_ = nowMs;
    pending_ = DecodedFrame();
    info = opened;
    return true;
}

void WorkerSession::close() {
    if (source_) {
        source_->close();
        source_.reset();
    }
    open_ = false;
    playing_ = false;
    eof_ = false;
    endedSent_ = false;
    needFrame_ = false;
    hasPending_ = false;
    epoch_ = 0;
    rate_ = 1.0;
    baseMediaMs_ = 0.0;
    baseWallMs_ = 0;
    pending_ = DecodedFrame();
}

void WorkerSession::play(uint64_t nowMs) {
    if (!open_ || playing_) return;
    baseWallMs_ = nowMs;
    playing_ = true;
}

void WorkerSession::pause(uint64_t nowMs) {
    if (!open_ || !playing_) return;
    baseMediaMs_ = positionAt(nowMs);
    playing_ = false;
}

bool WorkerSession::seek(int64_t ms, uint64_t nowMs) {
    if (!open_ || ms < 0) return false;
    const uint64_t target = static_cast<uint64_t>(ms);
    if (!source_->seek(target)) return false;
    ++epoch_;
    baseMediaMs_ = static_cast<double>(target);
    baseWallMs_ = nowMs;
    eof_ = false;
    endedSent_ = false;
    needFrame_ = true;
    hasPending_ = false;
    pending_ = DecodedFrame();
    return true;
}

bool WorkerSession::setRate(int32_t milli, uint64_t nowMs) {
    if (!open_ || milli < static_cast<int32_t>(kMinRateMilli) || milli > static_cast<int32_t>(kMaxRateMilli)) {
        return false;
    }
    baseMediaMs_ = positionAt(nowMs);
    baseWallMs_ = nowMs;
    rate_ = static_cast<double>(milli) / 1000.0;
    return true;
}

double WorkerSession::positionAt(uint64_t nowMs) const {
    double pos = baseMediaMs_;
    if (playing_ && nowMs > baseWallMs_) {
        pos += static_cast<double>(nowMs - baseWallMs_) * rate_;
    }
    return pos < 0.0 ? 0.0 : pos;
}

PumpResult WorkerSession::pump(uint64_t nowMs, DecodedFrame& out) {
    if (!open_) return {PumpStatus::Closed, 50, {}};
    if (!hasPending_) {
        if (eof_) {
            if (!endedSent_) {
                endedSent_ = true;
                return {PumpStatus::Ended, 50, {}};
            }
            return {PumpStatus::Idle, 100, {}};
        }
        DecodedFrame frame;
        ReadFrameStatus status = source_->readFrame(frame);
        if (status == ReadFrameStatus::EndOfStream) {
            eof_ = true;
            if (!endedSent_) {
                endedSent_ = true;
                return {PumpStatus::Ended, 50, {}};
            }
            return {PumpStatus::Idle, 100, {}};
        }
        if (status == ReadFrameStatus::Error) {
            return {PumpStatus::Error, 0, "decode failed"};
        }
        if (frame.width == 0 || frame.height == 0 || frame.stride != frame.width * 4 ||
            frame.bgra.size() != static_cast<size_t>(frame.stride) * frame.height) {
            return {PumpStatus::Error, 0, "invalid decoded frame"};
        }
        pending_ = std::move(frame);
        hasPending_ = true;
    }
    if (!playing_ && !needFrame_) return {PumpStatus::Idle, 100, {}};
    double pos = positionAt(nowMs);
    if (playing_) {
        double due = static_cast<double>(pending_.ptsMs);
        if (due > pos + 8.0) {
            double diff = due - pos;
            double wait = diff / std::max(0.25, rate_);
            uint64_t waitMs = static_cast<uint64_t>(std::ceil(std::max(1.0, std::min(wait, 50.0))));
            return {PumpStatus::Idle, std::max<uint64_t>(1, waitMs), {}};
        }
    }
    out = std::move(pending_);
    pending_ = DecodedFrame();
    hasPending_ = false;
    if (!playing_) needFrame_ = false;
    return {PumpStatus::Frame, 0, {}};
}

namespace {

bool waitInputReady(uint64_t timeoutMs) {
#ifdef _WIN32
    HANDLE h = GetStdHandle(STD_INPUT_HANDLE);
    if (h == nullptr || h == INVALID_HANDLE_VALUE) return false;
    DWORD available = 0;
    if (PeekNamedPipe(h, nullptr, 0, nullptr, &available, nullptr)) {
        if (available > 0) return true;
        uint64_t slept = 0;
        while (slept < timeoutMs) {
            uint64_t slice = std::min<uint64_t>(5, timeoutMs - slept);
            Sleep(static_cast<DWORD>(std::max<uint64_t>(1, slice)));
            slept += slice;
            if (PeekNamedPipe(h, nullptr, 0, nullptr, &available, nullptr)) {
                if (available > 0) return true;
            } else {
                return true;  // broken pipe: let readMessage observe EOF
            }
        }
        return false;
    }
    return true;  // not an anonymous pipe: attempt a blocking read
#else
    struct pollfd pfd;
    pfd.fd = STDIN_FILENO;
    pfd.events = POLLIN;
    pfd.revents = 0;
    int timeout = static_cast<int>(std::min<uint64_t>(timeoutMs, 1000));
    int r = ::poll(&pfd, 1, timeout);
    return r > 0;
#endif
}

bool sendError(std::ostream& out, uint32_t reqId, int32_t code, const std::string& message) {
    std::vector<uint8_t> payload = encodeError(code, redactLogLine(message));
    bool ok = writeMessage(out, MsgType::Error, reqId, payload);
    out.flush();
    return ok;
}

bool sendOk(std::ostream& out, uint32_t reqId) {
    bool ok = writeMessage(out, MsgType::Ok, reqId, nullptr, 0);
    out.flush();
    return ok;
}

}  // namespace

int runWorker(std::istream& in, std::ostream& out, FrameSourceFactory& factory, const WorkerOptions& options,
              WorkerClock clock) {
    WorkerSession session;
    bool helloDone = false;
    const uint64_t startedAt = clock();
    uint64_t lastActivity = startedAt;
    uint64_t nextWaitMs = 20;
    bool running = true;

    while (running) {
        uint64_t now = clock();

        if (session.isOpen()) {
            DecodedFrame frame;
            PumpResult pr = session.pump(now, frame);
            if (pr.status == PumpStatus::Frame) {
                FrameMeta meta;
                meta.epoch = session.epoch();
                meta.ptsMs = frame.ptsMs;
                meta.width = frame.width;
                meta.height = frame.height;
                meta.format = kFrameFormatBgra;
                meta.stride = frame.stride;
                std::vector<uint8_t> payload = encodeFrame(meta, frame.bgra.data(), frame.bgra.size());
                if (payload.empty() || !writeMessage(out, MsgType::Frame, 0, payload)) {
                    running = false;
                    break;
                }
                out.flush();
                lastActivity = now;
                nextWaitMs = 5;
            } else if (pr.status == PumpStatus::Ended) {
                std::vector<uint8_t> payload = encodeEnded(session.epoch());
                if (!writeMessage(out, MsgType::Ended, 0, payload)) {
                    running = false;
                    break;
                }
                out.flush();
                lastActivity = now;
                nextWaitMs = 50;
            } else if (pr.status == PumpStatus::Error) {
                sendError(out, 0, kErrDecodeFailed, pr.error);
                session.close();
                nextWaitMs = 50;
            } else if (pr.status == PumpStatus::Idle) {
                nextWaitMs = std::clamp<uint64_t>(pr.waitMs, 1, 50);
            } else {
                nextWaitMs = 20;
            }
        }

        now = clock();
        if (!helloDone && now - lastActivity > options.handshakeTimeoutMs) {
            break;
        }
        if (now - lastActivity > options.idleTimeoutMs) {
            break;
        }
        if (!session.isOpen() && helloDone) {
            nextWaitMs = std::min<uint64_t>(nextWaitMs, 25);
        }

        if (in.rdbuf() == nullptr) break;
        if (in.rdbuf()->in_avail() <= 0 && !waitInputReady(nextWaitMs)) continue;
        if (!in.good() && in.eof()) break;

        Header header;
        std::vector<uint8_t> payload;
        ReadStatus rs = readMessage(in, header, payload);
        if (rs == ReadStatus::Eof) break;
        if (rs != ReadStatus::Ok) {
            sendError(out, 0, kErrBadProtocol, "bad protocol");
            break;
        }
        lastActivity = clock();

        ByteReader reader(payload.data(), payload.size());
        switch (header.type) {
            case MsgType::Hello: {
                uint32_t version = 0, flags = 0;
                if (!decodeHello(payload, version, flags)) {
                    if (!sendError(out, header.reqId, kErrInvalidArgument, "bad hello")) running = false;
                    break;
                }
                if (version != kProtocolVersion) {
                    if (!sendError(out, header.reqId, kErrUnsupportedVersion, "unsupported version")) running = false;
                    break;
                }
                helloDone = true;
                std::vector<uint8_t> ack = encodeHelloAck(kProtocolVersion, factory.capabilities(), factory.backendId());
                if (!writeMessage(out, MsgType::HelloAck, header.reqId, ack)) running = false;
                out.flush();
                break;
            }
            case MsgType::Open: {
                if (!helloDone) {
                    if (!sendError(out, header.reqId, kErrBadProtocol, "hello required")) running = false;
                    break;
                }
                std::string url, userAgent;
                if (!decodeOpen(payload, url, userAgent)) {
                    if (!sendError(out, header.reqId, kErrInvalidArgument, "bad open")) running = false;
                    break;
                }
                if (validateClipUrl(url) != UrlVerdict::Ok) {
                    if (!sendError(out, header.reqId, kErrInvalidUrl, "invalid clip url")) running = false;
                    break;
                }
                if (!validateUserAgent(userAgent)) {
                    if (!sendError(out, header.reqId, kErrInvalidUserAgent, "invalid user agent")) running = false;
                    break;
                }
                VideoInfo info;
                int32_t errCode = kErrNone;
                std::string errMsg;
                uint64_t openNow = clock();
                if (!session.open(factory, url, userAgent, nullptr, openNow, info, errCode, errMsg)) {
                    if (!sendError(out, header.reqId, errCode == kErrNone ? kErrOpenFailed : errCode,
                                   errMsg.empty() ? "open failed" : errMsg)) {
                        running = false;
                    }
                    break;
                }
                lastActivity = clock();
                std::vector<uint8_t> opened = encodeOpened(info.width, info.height, info.durationMs, info.backend);
                if (!writeMessage(out, MsgType::Opened, header.reqId, opened)) running = false;
                out.flush();
                break;
            }
            case MsgType::Play: {
                if (!session.isOpen()) {
                    if (!sendError(out, header.reqId, kErrNotOpen, "not open")) running = false;
                    break;
                }
                session.play(clock());
                if (!sendOk(out, header.reqId)) running = false;
                break;
            }
            case MsgType::Pause: {
                if (!session.isOpen()) {
                    if (!sendError(out, header.reqId, kErrNotOpen, "not open")) running = false;
                    break;
                }
                session.pause(clock());
                if (!sendOk(out, header.reqId)) running = false;
                break;
            }
            case MsgType::Seek: {
                if (!session.isOpen()) {
                    if (!sendError(out, header.reqId, kErrNotOpen, "not open")) running = false;
                    break;
                }
                int64_t ms = 0;
                if (!decodeSeek(payload, ms) || ms < 0) {
                    if (!sendError(out, header.reqId, kErrInvalidArgument, "bad seek")) running = false;
                    break;
                }
                if (!session.seek(ms, clock())) {
                    if (!sendError(out, header.reqId, kErrSeekFailed, "seek failed")) running = false;
                    break;
                }
                if (!sendOk(out, header.reqId)) running = false;
                break;
            }
            case MsgType::SetRate: {
                if (!session.isOpen()) {
                    if (!sendError(out, header.reqId, kErrNotOpen, "not open")) running = false;
                    break;
                }
                int32_t milli = 0;
                if (!decodeRate(payload, milli) || !session.setRate(milli, clock())) {
                    if (!sendError(out, header.reqId, kErrInvalidArgument, "bad rate")) running = false;
                    break;
                }
                if (!sendOk(out, header.reqId)) running = false;
                break;
            }
            case MsgType::Ping: {
                std::vector<uint8_t> pong = payload;
                if (!writeMessage(out, MsgType::Pong, header.reqId, pong)) running = false;
                out.flush();
                break;
            }
            case MsgType::Close: {
                session.close();
                sendOk(out, header.reqId);
                running = false;
                break;
            }
            default: {
                (void)reader;
                if (!sendError(out, header.reqId, kErrBadProtocol, "unexpected message")) running = false;
                break;
            }
        }
        if (!out.good()) running = false;
    }

    session.close();
    out.flush();
    return 0;
}

}  // namespace xmv
