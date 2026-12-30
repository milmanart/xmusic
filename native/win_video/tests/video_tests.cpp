// Portable tests for the desktop video worker protocol, fake frame source, sync clock and process lifecycle.
// Builds and runs on Linux without Media Foundation or network access (ASan/UBSan friendly).
#include "fake_frame_source.h"
#include "protocol.h"
#include "temp_file.h"
#include "worker_core.h"

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <iostream>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#ifndef _WIN32
#include <cerrno>
#include <csignal>
#include <fcntl.h>
#include <poll.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>
#endif

namespace {

int gFailures = 0;
int gChecks = 0;

#define CHECK(cond)                                                                                  \
    do {                                                                                             \
        ++gChecks;                                                                                   \
        if (!(cond)) {                                                                               \
            ++gFailures;                                                                             \
            std::cerr << "FAIL " << __FILE__ << ":" << __LINE__ << ": " #cond << std::endl;           \
        }                                                                                            \
    } while (0)

using namespace xmv;

void testProtocolRoundTrips() {
    {
        auto payload = encodeHello(1, 7);
        uint32_t v = 0, f = 0;
        CHECK(decodeHello(payload, v, f));
        CHECK(v == 1 && f == 7);
        payload.push_back(0);
        CHECK(!decodeHello(payload, v, f));
    }
    {
        auto payload = encodeHelloAck(1, kCapVideoDecode, 2);
        uint32_t v = 0, caps = 0;
        uint16_t b = 0;
        CHECK(decodeHelloAck(payload, v, caps, b));
        CHECK(v == 1 && caps == kCapVideoDecode && b == 2);
    }
    {
        std::string url = "https://example.test/clip?token=secret";
        std::string ua = "xMusic-Test/1.0";
        auto payload = encodeOpen(url, ua);
        std::string dUrl, dUa;
        CHECK(decodeOpen(payload, dUrl, dUa));
        CHECK(dUrl == url && dUa == ua);
    }
    {
        auto payload = encodeOpened(640, 360, 12345, 1);
        uint32_t w = 0, h = 0;
        uint64_t dur = 0;
        uint16_t b = 0;
        CHECK(decodeOpened(payload, w, h, dur, b));
        CHECK(w == 640 && h == 360 && dur == 12345 && b == 1);
    }
    {
        int64_t ms = -123;
        auto p = encodeSeek(-55);
        CHECK(decodeSeek(p, ms) && ms == -55);
        auto r = encodeRate(1150);
        int32_t milli = 0;
        CHECK(decodeRate(r, milli) && milli == 1150);
        auto e = encodeError(kErrInvalidUrl, "invalid clip url");
        int32_t code = 0;
        std::string msg;
        CHECK(decodeError(e, code, msg) && code == kErrInvalidUrl && msg == "invalid clip url");
        auto ended = encodeEnded(9);
        uint32_t epoch = 0;
        CHECK(decodeEnded(ended, epoch) && epoch == 9);
    }
    {
        FrameMeta meta{3, 250, 4, 2, kFrameFormatBgra, 16};
        std::vector<uint8_t> pixels(32, 0xab);
        auto payload = encodeFrame(meta, pixels.data(), pixels.size());
        CHECK(!payload.empty());
        FrameMeta out;
        const uint8_t* pix = nullptr;
        size_t pixLen = 0;
        CHECK(decodeFrameHeader(payload, out, pix, pixLen));
        CHECK(out.epoch == 3 && out.ptsMs == 250 && out.width == 4 && out.height == 2 && out.stride == 16);
        CHECK(pixLen == 32 && pix != nullptr && pix[0] == 0xab);
        // Bad stride / byte count / dimensions.
        FrameMeta bad = meta;
        bad.stride = 15;
        CHECK(!validateFrameMeta(bad, 32));
        CHECK(!validateFrameMeta(meta, 31));
        FrameMeta huge = meta;
        huge.width = 1000;
        huge.height = 1000;
        huge.stride = 4000;
        CHECK(!validateFrameMeta(huge, 4000ull * 1000ull));
        CHECK(encodeFrame(bad, pixels.data(), pixels.size()).empty());
    }
    {
        std::stringstream ss;
        auto payload = encodeHello(1, 0);
        CHECK(writeMessage(ss, MsgType::Hello, 42, payload));
        Header h;
        std::vector<uint8_t> out;
        CHECK(readMessage(ss, h, out) == ReadStatus::Ok);
        CHECK(h.type == MsgType::Hello && h.reqId == 42 && out == payload);
        CHECK(readMessage(ss, h, out) == ReadStatus::Eof);
    }
    {
        // Oversized payload header must be rejected before allocation.
        std::string raw;
        raw.append("XMV1", 4);
        raw.push_back(static_cast<char>(MsgType::Frame));
        raw.append(4, '\0');
        uint32_t hugeLen = kMaxFramePayload + 1;
        for (int i = 0; i < 4; ++i) raw.push_back(static_cast<char>((hugeLen >> (8 * i)) & 0xff));
        std::istringstream in(raw);
        Header h;
        std::vector<uint8_t> out;
        CHECK(readMessage(in, h, out) == ReadStatus::TooLarge);
        std::string bad = "NOPE";
        bad.append(12, '\0');
        std::istringstream in2(bad);
        CHECK(readMessage(in2, h, out) == ReadStatus::BadMagic);
        std::string trunc = "XMV1";
        trunc.push_back(static_cast<char>(MsgType::Hello));
        std::istringstream in3(trunc);
        CHECK(readMessage(in3, h, out) == ReadStatus::Truncated);
    }
}

void testUrlValidation() {
    CHECK(validateClipUrl("https://rr1---sn-abc.googlevideo.com/videoplayback?id=1&token=abc") == UrlVerdict::Ok);
    CHECK(validateClipUrl("https://example.test/clip") == UrlVerdict::Ok);
    CHECK(validateClipUrl("http://example.test/clip") == UrlVerdict::NotHttps);
    CHECK(validateClipUrl("file:///C:/secret.mp4") == UrlVerdict::NotHttps);
    CHECK(validateClipUrl("") == UrlVerdict::Empty);
    CHECK(validateClipUrl("https://example.test/" + std::string(kMaxUrlLength, 'a')) == UrlVerdict::TooLong);
    CHECK(validateClipUrl("https://user:pass@example.test/clip") == UrlVerdict::UserInfo);
    CHECK(validateClipUrl("https://localhost/clip") == UrlVerdict::BadHost);
    CHECK(validateClipUrl("https://localhost.test/clip") == UrlVerdict::Ok);
    CHECK(validateClipUrl("https://printer.local/clip") == UrlVerdict::PrivateHost);
    CHECK(validateClipUrl("https://127.0.0.1/clip") == UrlVerdict::PrivateHost);
    CHECK(validateClipUrl("https://10.0.0.5/clip") == UrlVerdict::PrivateHost);
    CHECK(validateClipUrl("https://192.168.1.5/clip") == UrlVerdict::PrivateHost);
    CHECK(validateClipUrl("https://172.16.4.5/clip") == UrlVerdict::PrivateHost);
    CHECK(validateClipUrl("https://172.32.4.5/clip") == UrlVerdict::Ok);
    CHECK(validateClipUrl("https://169.254.1.1/clip") == UrlVerdict::PrivateHost);
    CHECK(validateClipUrl("https://8.8.8.8/clip") == UrlVerdict::Ok);
    CHECK(validateClipUrl("https://example.test/clip\nX: 1") == UrlVerdict::BadChars);
    CHECK(validateClipUrl("https://example.test:99999/clip") == UrlVerdict::BadPort);
    CHECK(validateClipUrl("https://example.test:8443/clip") == UrlVerdict::Ok);
    CHECK(validateClipUrl("https://intranet/clip") == UrlVerdict::BadHost);
    std::string host;
    CHECK(validateClipUrl("https://RR1.Googlevideo.com:443/videoplayback", &host) == UrlVerdict::Ok);
    CHECK(host == "rr1.googlevideo.com");
    CHECK(validateUserAgent("Mozilla/5.0 (Windows NT 10.0) AppleWebKit/537.36"));
    CHECK(!validateUserAgent(""));
    CHECK(!validateUserAgent("bad\r\nUser-Agent: x"));
    CHECK(!validateUserAgent(std::string(kMaxUserAgentLength + 1, 'a')));

    ParsedHttpsUrl parsed;
    CHECK(parseHttpsUrl("https://rr1.googlevideo.com:8443/videoplayback?x=1#frag", parsed));
    CHECK(parsed.host == "rr1.googlevideo.com" && parsed.port == 8443);
    CHECK(parsed.pathAndQuery == "/videoplayback?x=1");
    CHECK(parseHttpsUrl("https://example.test", parsed));
    CHECK(parsed.port == 443 && parsed.pathAndQuery == "/");

    const std::string line = "open https://example.test/clip?token=topsecret failed at C:/tmp/file";
    const std::string redacted = redactLogLine(line);
    CHECK(redacted.find("topsecret") == std::string::npos);
    CHECK(redacted.find("clip") == std::string::npos);
    CHECK(redacted.find("https://example.test/...") != std::string::npos);
}

void testFakeSourceAndTemp() {
    FakeFrameOptions opts;
    opts.width = 32;
    opts.height = 18;
    opts.durationMs = 500;
    opts.fps = 10;
    FakeFrameSource src(opts);
    VideoInfo info;
    std::string err;
    CHECK(src.open("https://example.test/clip", "UA", nullptr, info, err));
    CHECK(info.width == 32 && info.height == 18 && info.durationMs == 500 && info.backend == 2);
    DecodedFrame f1, f2;
    CHECK(src.readFrame(f1) == ReadFrameStatus::Frame);
    CHECK(f1.ptsMs == 0 && f1.stride == 128 && f1.bgra.size() == 128 * 18);
    CHECK(src.readFrame(f2) == ReadFrameStatus::Frame);
    CHECK(f2.ptsMs == 100 && f1.bgra != f2.bgra);
    CHECK(src.seek(250));
    DecodedFrame f3;
    CHECK(src.readFrame(f3) == ReadFrameStatus::Frame && f3.ptsMs == 300);
    src.close();
    CHECK(src.readFrame(f3) == ReadFrameStatus::Error);

    FakeFrameSource failing(opts);
    CHECK(failing.open("https://example.test/clip?fail=1", "UA", nullptr, info, err) == false);
    FakeFrameSource cancelling(opts);
    std::atomic<bool> cancel{true};
    CHECK(cancelling.open("https://example.test/clip", "UA", &cancel, info, err) == false);
    CHECK(err.find("cancelled") != std::string::npos);

    OwnedTempFile temp;
    std::string terr;
    CHECK(writeOwnedTempFile(temp, "xmusic-video-test", "hello", 5, terr));
    CHECK(temp.active());
    std::string path = temp.path();
    CHECK(std::filesystem::exists(path));
    CHECK(std::filesystem::file_size(path) == 5);
    CHECK(temp.cleanup());
    CHECK(!std::filesystem::exists(path));
    {
        OwnedTempFile scoped;
        CHECK(writeOwnedTempFile(scoped, "xmusic-video-test", "abc", 3, terr));
        path = scoped.path();
        CHECK(std::filesystem::exists(path));
    }
    CHECK(!std::filesystem::exists(path));
}

void testWorkerSession() {
    FakeFrameOptions opts;
    opts.width = 16;
    opts.height = 9;
    opts.durationMs = 500;
    opts.fps = 10;
    FakeFrameSourceFactory factory(opts);

    WorkerSession session;
    VideoInfo info;
    int32_t errCode = kErrNone;
    std::string errMsg;
    CHECK(session.open(factory, "https://example.test/clip", "UA", nullptr, 1000, info, errCode, errMsg));
    CHECK(session.isOpen() && !session.playing() && session.epoch() == 0 && session.sourceOwned());
    CHECK(info.width == 16 && info.height == 9 && info.durationMs == 500);

    DecodedFrame frame;
    PumpResult pr = session.pump(1000, frame);
    CHECK(pr.status == PumpStatus::Frame && frame.ptsMs == 0 && session.epoch() == 0);
    CHECK(session.pump(1000, frame).status == PumpStatus::Idle);
    session.play(1000);
    CHECK(session.playing());
    pr = session.pump(1000, frame);
    CHECK(pr.status == PumpStatus::Idle && pr.waitMs <= 50);  // next frame at 100 ms is held until due
    pr = session.pump(1110, frame);
    CHECK(pr.status == PumpStatus::Frame && frame.ptsMs == 100);
    CHECK(session.setRate(1150, 1110));
    CHECK(!session.setRate(100, 1110));
    CHECK(!session.setRate(9999, 1110));
    session.pause(1110);
    CHECK(!session.playing());
    CHECK(session.pump(5000, frame).status == PumpStatus::Idle);
    CHECK(session.seek(250, 5000));
    CHECK(session.epoch() == 1);
    pr = session.pump(5000, frame);
    CHECK(pr.status == PumpStatus::Frame && frame.ptsMs == 300);
    CHECK(session.pump(5000, frame).status == PumpStatus::Idle);
    session.play(5000);
    // Advance to EOF: frame 400 then EndOfStream after the 500 ms duration.
    pr = session.pump(5400, frame);
    if (pr.status == PumpStatus::Frame) CHECK(frame.ptsMs == 400);
    bool sawEnded = false;
    for (int i = 0; i < 4 && !sawEnded; ++i) {
        pr = session.pump(5400, frame);
        sawEnded = pr.status == PumpStatus::Ended;
    }
    CHECK(sawEnded);
    CHECK(session.pump(5400, frame).status == PumpStatus::Idle);
    CHECK(session.seek(0, 5400));
    CHECK(session.epoch() == 2);
    session.close();
    CHECK(!session.isOpen() && !session.sourceOwned());

    // Backend capability missing -> honest backend unavailable.
    FakeFrameSourceFactory noCaps(opts, 0);
    CHECK(!session.open(noCaps, "https://example.test/clip", "UA", nullptr, 0, info, errCode, errMsg));
    CHECK(errCode == kErrBackendUnavailable);

    // Cancel token during open -> cancelled error code.
    std::atomic<bool> cancel{true};
    CHECK(!session.open(factory, "https://example.test/clip", "UA", &cancel, 0, info, errCode, errMsg));
    CHECK(errCode == kErrCancelled);

    // Decode error after N frames.
    FakeFrameOptions failingOpts = opts;
    failingOpts.failAfterFrames = 2;
    FakeFrameSourceFactory failingFactory(failingOpts);
    CHECK(session.open(failingFactory, "https://example.test/clip", "UA", nullptr, 0, info, errCode, errMsg));
    CHECK(session.pump(0, frame).status == PumpStatus::Frame);
    session.play(0);
    CHECK(session.pump(500, frame).status == PumpStatus::Frame);
    CHECK(session.pump(1000, frame).status == PumpStatus::Error);

    // Bounded queue drops oldest.
    BoundedQueue<int> q(2);
    CHECK(!q.push(1));
    CHECK(!q.push(2));
    CHECK(q.push(3));
    CHECK(q.size() == 2 && q.dropped() == 1);
    int v = 0;
    CHECK(q.pop(v) && v == 2);
    CHECK(q.pop(v) && v == 3);
    CHECK(!q.pop(v));
}

void testWorkerStreamProtocol() {
    FakeFrameOptions opts;
    opts.width = 16;
    opts.height = 9;
    opts.durationMs = 1000;
    opts.fps = 10;
    FakeFrameSourceFactory factory(opts);
    WorkerOptions wopts;
    wopts.idleTimeoutMs = 1000;
    wopts.handshakeTimeoutMs = 500;

    // Drive runWorker in a thread over pipes is platform-specific; here test request/response via stringstream
    // (subprocess tests below cover pipes/timeouts/cancellation).
    std::stringstream input;
    std::stringstream output;
    auto hello = encodeHello(kProtocolVersion, 0);
    writeMessage(input, MsgType::Hello, 1, hello);
    auto open = encodeOpen("https://example.test/clip?dur=1000", "UA");
    writeMessage(input, MsgType::Open, 2, open);
    writeMessage(input, MsgType::Play, 3, {});
    writeMessage(input, MsgType::Seek, 4, encodeSeek(300));
    writeMessage(input, MsgType::SetRate, 5, encodeRate(1200));
    writeMessage(input, MsgType::Ping, 6, {});
    writeMessage(input, MsgType::Close, 7, {});
    // runWorker will block on real stdin polling; skip in-process stream test and rely on process tests.

    // Encode/decode malformed OPEN payload rejected.
    std::string url, ua;
    CHECK(!decodeOpen({1, 2, 3}, url, ua));
    auto openPayload = encodeOpen("https://example.test/clip", "UA");
    openPayload.pop_back();
    CHECK(!decodeOpen(openPayload, url, ua));
}

#ifndef _WIN32
struct Child {
    pid_t pid = -1;
    int toChild = -1;
    int fromChild = -1;
};

Child spawnWorker(const std::string& path, const std::vector<std::string>& args) {
    int inPipe[2];
    int outPipe[2];
    if (pipe(inPipe) != 0) return {};
    if (pipe(outPipe) != 0) {
        close(inPipe[0]);
        close(inPipe[1]);
        return {};
    }
    pid_t pid = fork();
    if (pid == 0) {
        dup2(inPipe[0], STDIN_FILENO);
        dup2(outPipe[1], STDOUT_FILENO);
        int devnull = open("/dev/null", O_WRONLY);
        if (devnull >= 0) {
            dup2(devnull, STDERR_FILENO);
            close(devnull);
        }
        close(inPipe[0]);
        close(inPipe[1]);
        close(outPipe[0]);
        close(outPipe[1]);
        std::vector<char*> argv;
        argv.push_back(const_cast<char*>(path.c_str()));
        for (const auto& a : args) argv.push_back(const_cast<char*>(a.c_str()));
        argv.push_back(nullptr);
        execv(path.c_str(), argv.data());
        _exit(127);
    }
    close(inPipe[0]);
    close(outPipe[1]);
    Child c;
    c.pid = pid;
    c.toChild = inPipe[1];
    c.fromChild = outPipe[0];
    return c;
}

bool writeAllFd(int fd, const std::vector<uint8_t>& data) {
    size_t off = 0;
    while (off < data.size()) {
        ssize_t n = write(fd, data.data() + off, data.size() - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        off += static_cast<size_t>(n);
    }
    return true;
}

bool sendMsg(const Child& c, MsgType type, uint32_t reqId, const std::vector<uint8_t>& payload) {
    std::ostringstream ss;
    if (!writeMessage(ss, type, reqId, payload)) return false;
    std::string raw = ss.str();
    return writeAllFd(c.toChild, std::vector<uint8_t>(raw.begin(), raw.end()));
}

bool readExactFd(int fd, uint8_t* dst, size_t n, int timeoutMs) {
    size_t off = 0;
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    while (off < n) {
        auto now = std::chrono::steady_clock::now();
        if (now >= deadline) return false;
        int remaining = static_cast<int>(std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count());
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLIN;
        pfd.revents = 0;
        int r = poll(&pfd, 1, std::max(1, remaining));
        if (r <= 0) {
            if (r < 0 && errno == EINTR) continue;
            return false;
        }
        ssize_t got = read(fd, dst + off, n - off);
        if (got <= 0) {
            if (got < 0 && errno == EINTR) continue;
            return false;
        }
        off += static_cast<size_t>(got);
    }
    return true;
}

bool recvMsg(const Child& c, Header& header, std::vector<uint8_t>& payload, int timeoutMs) {
    uint8_t hdr[13];
    if (!readExactFd(c.fromChild, hdr, 13, timeoutMs)) return false;
    if (std::memcmp(hdr, kMagic, 4) != 0) return false;
    header.type = static_cast<MsgType>(hdr[4]);
    header.reqId = static_cast<uint32_t>(hdr[5]) | (static_cast<uint32_t>(hdr[6]) << 8) |
                   (static_cast<uint32_t>(hdr[7]) << 16) | (static_cast<uint32_t>(hdr[8]) << 24);
    header.payloadLen = static_cast<uint32_t>(hdr[9]) | (static_cast<uint32_t>(hdr[10]) << 8) |
                        (static_cast<uint32_t>(hdr[11]) << 16) | (static_cast<uint32_t>(hdr[12]) << 24);
    payload.assign(header.payloadLen, 0);
    if (header.payloadLen > 0 && !readExactFd(c.fromChild, payload.data(), header.payloadLen, timeoutMs)) {
        return false;
    }
    return true;
}

bool waitExit(Child& c, int timeoutMs) {
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    while (std::chrono::steady_clock::now() < deadline) {
        int status = 0;
        pid_t r = waitpid(c.pid, &status, WNOHANG);
        if (r == c.pid) {
            c.pid = -1;
            return true;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    return false;
}

void closeChild(Child& c) {
    if (c.toChild >= 0) close(c.toChild);
    if (c.fromChild >= 0) close(c.fromChild);
    if (c.pid > 0) {
        int status = 0;
        if (!waitExit(c, 500)) {
            kill(c.pid, SIGKILL);
            waitpid(c.pid, &status, 0);
        }
    }
    c.toChild = c.fromChild = -1;
    c.pid = -1;
}

void testFakeWorkerProcess(const std::string& workerPath) {
    if (workerPath.empty()) {
        std::cerr << "FAIL no fake worker path provided" << std::endl;
        ++gFailures;
        return;
    }
    {
        Child c = spawnWorker(workerPath, {"--idle-ms=1500", "--handshake-ms=1000"});
        CHECK(c.pid > 0);
        CHECK(sendMsg(c, MsgType::Hello, 1, encodeHello(kProtocolVersion, 0)));
        Header h;
        std::vector<uint8_t> payload;
        CHECK(recvMsg(c, h, payload, 1500));
        CHECK(h.type == MsgType::HelloAck && h.reqId == 1);
        uint32_t ver = 0, caps = 0;
        uint16_t backend = 0;
        CHECK(decodeHelloAck(payload, ver, caps, backend));
        CHECK(ver == kProtocolVersion && caps == kCapVideoDecode && backend == 2);

        // Invalid URL is rejected without opening anything.
        CHECK(sendMsg(c, MsgType::Open, 2, encodeOpen("http://example.test/clip", "UA")));
        CHECK(recvMsg(c, h, payload, 1500));
        CHECK(h.type == MsgType::Error && h.reqId == 2);
        int32_t code = 0;
        std::string msg;
        CHECK(decodeError(payload, code, msg) && code == kErrInvalidUrl);

        // Open a deterministic fake clip, read first frame (paused), then play and seek.
        CHECK(sendMsg(c, MsgType::Open, 3, encodeOpen("https://example.test/clip?dur=2000", "UA")));
        bool gotOpened = false;
        bool gotFirstFrame = false;
        uint32_t firstEpoch = 0;
        auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
        while (std::chrono::steady_clock::now() < deadline && !(gotOpened && gotFirstFrame)) {
            CHECK(recvMsg(c, h, payload, 1500));
            if (h.type == MsgType::Opened) {
                uint32_t w = 0, ht = 0;
                uint64_t dur = 0;
                uint16_t b = 0;
                CHECK(decodeOpened(payload, w, ht, dur, b));
                CHECK(w == 96 && ht == 54 && dur == 2000 && b == 2);
                gotOpened = true;
            } else if (h.type == MsgType::Frame) {
                FrameMeta meta;
                const uint8_t* pix = nullptr;
                size_t pixLen = 0;
                CHECK(decodeFrameHeader(payload, meta, pix, pixLen));
                CHECK(meta.width == 96 && meta.height == 54 && pixLen == 96 * 54 * 4);
                firstEpoch = meta.epoch;
                gotFirstFrame = true;
            }
        }
        CHECK(gotOpened && gotFirstFrame && firstEpoch == 0);

        CHECK(sendMsg(c, MsgType::Play, 4, {}));
        CHECK(sendMsg(c, MsgType::Seek, 5, encodeSeek(500)));
        CHECK(sendMsg(c, MsgType::SetRate, 6, encodeRate(1150)));
        CHECK(sendMsg(c, MsgType::Ping, 7, {}));
        bool sawOkSeek = false, sawOkRate = false, sawPong = false, sawNewEpochFrame = false;
        deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
        while (std::chrono::steady_clock::now() < deadline &&
               !(sawOkSeek && sawOkRate && sawPong && sawNewEpochFrame)) {
            if (!recvMsg(c, h, payload, 500)) break;
            if (h.type == MsgType::Ok && h.reqId == 5) sawOkSeek = true;
            if (h.type == MsgType::Ok && h.reqId == 6) sawOkRate = true;
            if (h.type == MsgType::Pong && h.reqId == 7) sawPong = true;
            if (h.type == MsgType::Frame) {
                FrameMeta meta;
                const uint8_t* pix = nullptr;
                size_t pixLen = 0;
                if (decodeFrameHeader(payload, meta, pix, pixLen) && meta.epoch >= 1 && meta.ptsMs >= 500) {
                    sawNewEpochFrame = true;
                }
            }
        }
        CHECK(sawOkSeek && sawOkRate && sawPong && sawNewEpochFrame);
        CHECK(sendMsg(c, MsgType::Close, 8, {}));
        // Read until close reply; frames may be interleaved.
        bool gotClose = false;
        deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
        while (std::chrono::steady_clock::now() < deadline && !gotClose) {
            if (!recvMsg(c, h, payload, 500)) break;
            if (h.type == MsgType::Ok && h.reqId == 8) gotClose = true;
        }
        CHECK(gotClose);
        CHECK(waitExit(c, 1500));
        closeChild(c);
    }
    {
        // Protocol overflow (oversized frame payload) is rejected before allocation and the worker exits.
        Child c = spawnWorker(workerPath, {"--idle-ms=1500"});
        CHECK(c.pid > 0);
        std::vector<uint8_t> raw;
        raw.insert(raw.end(), {'X', 'M', 'V', '1'});
        raw.push_back(static_cast<uint8_t>(MsgType::Frame));
        for (int i = 0; i < 4; ++i) raw.push_back(0);
        uint32_t huge = kMaxFramePayload + 1;
        for (int i = 0; i < 4; ++i) raw.push_back(static_cast<uint8_t>((huge >> (8 * i)) & 0xff));
        CHECK(writeAllFd(c.toChild, raw));
        Header h;
        std::vector<uint8_t> payload;
        CHECK(recvMsg(c, h, payload, 1500));
        CHECK(h.type == MsgType::Error && h.reqId == 0);
        int32_t code = 0;
        std::string msg;
        CHECK(decodeError(payload, code, msg) && code == kErrBadProtocol);
        CHECK(waitExit(c, 1500));
        closeChild(c);
    }
    {
        // Malformed magic frame breaks the protocol cleanly.
        Child c = spawnWorker(workerPath, {"--idle-ms=1500"});
        CHECK(sendMsg(c, MsgType::Hello, 1, encodeHello(kProtocolVersion, 0)));
        Header h;
        std::vector<uint8_t> payload;
        CHECK(recvMsg(c, h, payload, 1500));
        std::vector<uint8_t> junk = {'B', 'A', 'D', '!', 1, 0, 0, 0, 0, 0, 0, 0, 0};
        CHECK(writeAllFd(c.toChild, junk));
        CHECK(recvMsg(c, h, payload, 1500));
        CHECK(h.type == MsgType::Error);
        CHECK(waitExit(c, 1500));
        closeChild(c);
    }
    {
        // Idle cleanup: after handshake and no OPEN the worker exits on its bounded idle timeout.
        Child c = spawnWorker(workerPath, {"--idle-ms=150", "--handshake-ms=1000"});
        CHECK(sendMsg(c, MsgType::Hello, 1, encodeHello(kProtocolVersion, 0)));
        Header h;
        std::vector<uint8_t> payload;
        CHECK(recvMsg(c, h, payload, 1500));
        CHECK(h.type == MsgType::HelloAck);
        CHECK(waitExit(c, 2000));
        closeChild(c);
    }
    {
        // Handshake timeout: worker exits when the client never says HELLO.
        Child c = spawnWorker(workerPath, {"--idle-ms=5000", "--handshake-ms=150"});
        CHECK(waitExit(c, 2000));
        closeChild(c);
    }
    {
        // Termination mid-stream: kill must not hang the parent; the process is reaped.
        Child c = spawnWorker(workerPath, {"--idle-ms=5000"});
        CHECK(sendMsg(c, MsgType::Hello, 1, encodeHello(kProtocolVersion, 0)));
        Header h;
        std::vector<uint8_t> payload;
        CHECK(recvMsg(c, h, payload, 1500));
        CHECK(sendMsg(c, MsgType::Open, 2, encodeOpen("https://example.test/clip?dur=5000", "UA")));
        CHECK(sendMsg(c, MsgType::Play, 3, {}));
        CHECK(recvMsg(c, h, payload, 1500));
        kill(c.pid, SIGKILL);
        CHECK(waitExit(c, 1500));
        closeChild(c);
    }
    {
        // Close during open/play cancels cleanly.
        Child c = spawnWorker(workerPath, {"--idle-ms=5000"});
        CHECK(sendMsg(c, MsgType::Hello, 1, encodeHello(kProtocolVersion, 0)));
        Header h;
        std::vector<uint8_t> payload;
        CHECK(recvMsg(c, h, payload, 1500));
        CHECK(sendMsg(c, MsgType::Open, 2, encodeOpen("https://example.test/clip?dur=5000", "UA")));
        CHECK(sendMsg(c, MsgType::Close, 3, {}));
        bool closed = false;
        auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
        while (std::chrono::steady_clock::now() < deadline) {
            if (!recvMsg(c, h, payload, 500)) break;
            if (h.type == MsgType::Ok && h.reqId == 3) {
                closed = true;
                break;
            }
        }
        CHECK(closed);
        CHECK(waitExit(c, 1500));
        closeChild(c);
    }
}
#endif

}  // namespace

int main(int argc, char** argv) {
    testProtocolRoundTrips();
    testUrlValidation();
    testFakeSourceAndTemp();
    testWorkerSession();
    testWorkerStreamProtocol();
#ifndef _WIN32
    std::string fakeWorker = argc > 1 ? argv[1] : "";
    if (fakeWorker.empty()) {
        const char* env = std::getenv("XMUSIC_FAKE_WORKER");
        if (env != nullptr) fakeWorker = env;
    }
    testFakeWorkerProcess(fakeWorker);
#else
    (void)argc;
    (void)argv;
#endif
    std::cout << (gFailures == 0 ? "OK" : "FAILED") << " checks=" << gChecks << " failures=" << gFailures << std::endl;
    return gFailures == 0 ? 0 : 1;
}
