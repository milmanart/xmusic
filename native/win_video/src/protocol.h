// Bounded binary protocol shared by the desktop video worker and its JVM client.
// Portable C++17: no Windows headers, no third-party dependencies.
#pragma once

#include <cstddef>
#include <cstdint>
#include <istream>
#include <ostream>
#include <string>
#include <vector>

namespace xmv {

constexpr uint32_t kProtocolVersion = 1;
constexpr uint8_t kMagic[4] = {'X', 'M', 'V', '1'};
constexpr size_t kHeaderSize = 13;  // magic(4) + type(1) + reqId(4) + payloadLen(4)

constexpr uint32_t kMaxUrlLength = 8192;
constexpr uint32_t kMaxUserAgentLength = 1024;
constexpr uint32_t kMaxControlPayload = 128 * 1024;
constexpr uint32_t kMaxFramePayload = 8 * 1024 * 1024;
constexpr uint32_t kMaxFrameDimension = 4096;
constexpr uint32_t kMaxOutputFrameBytes = 2048 * 1024;  // 640x360 BGRA is 921600; allow modest headroom
constexpr uint32_t kMaxRateMilli = 4000;
constexpr uint32_t kMinRateMilli = 250;

constexpr uint32_t kCapVideoDecode = 1u << 0;

enum class MsgType : uint8_t {
    Hello = 0x01,
    Open = 0x02,
    Play = 0x03,
    Pause = 0x04,
    Seek = 0x05,
    SetRate = 0x06,
    Ping = 0x07,
    Close = 0x08,

    HelloAck = 0x81,
    Opened = 0x82,
    Ok = 0x83,
    Pong = 0x84,
    Error = 0x85,
    Frame = 0x86,
    Ended = 0x87,
};

enum ErrorCode : int32_t {
    kErrNone = 0,
    kErrBadProtocol = 1,
    kErrUnsupportedVersion = 2,
    kErrInvalidUrl = 3,
    kErrInvalidUserAgent = 4,
    kErrOpenFailed = 5,
    kErrNotOpen = 6,
    kErrInvalidArgument = 7,
    kErrSeekFailed = 8,
    kErrDecodeFailed = 9,
    kErrCancelled = 10,
    kErrBackendUnavailable = 11,
    kErrInternal = 12,
};

enum class ReadStatus {
    Ok,
    Eof,
    Truncated,
    BadMagic,
    TooLarge,
    IoError,
};

struct Header {
    MsgType type = MsgType::Hello;
    uint32_t reqId = 0;
    uint32_t payloadLen = 0;
};

class ByteWriter {
public:
    void putU8(uint8_t v);
    void putU16(uint16_t v);
    void putU32(uint32_t v);
    void putU64(uint64_t v);
    void putI32(int32_t v);
    void putI64(int64_t v);
    bool putString16(const std::string& s);
    bool putBytes(const uint8_t* data, size_t len);

    const std::vector<uint8_t>& data() const { return data_; }
    std::vector<uint8_t> take() { return std::move(data_); }
    size_t size() const { return data_.size(); }

private:
    std::vector<uint8_t> data_;
};

class ByteReader {
public:
    ByteReader(const uint8_t* data, size_t size) : data_(data), size_(size) {}

    bool ok() const { return ok_; }
    bool atEnd() const { return pos_ == size_; }
    size_t remaining() const { return ok_ ? size_ - pos_ : 0; }

    uint8_t u8();
    uint16_t u16();
    uint32_t u32();
    uint64_t u64();
    int32_t i32();
    int64_t i64();
    std::string string16(size_t maxLen);
    bool skip(size_t len);

private:
    bool require(size_t n);

    const uint8_t* data_;
    size_t size_;
    size_t pos_ = 0;
    bool ok_ = true;
};

uint32_t maxPayloadForType(MsgType type);
bool isKnownMessageType(MsgType type);

std::vector<uint8_t> encodeHello(uint32_t version, uint32_t flags);
bool decodeHello(const std::vector<uint8_t>& payload, uint32_t& version, uint32_t& flags);

std::vector<uint8_t> encodeHelloAck(uint32_t version, uint32_t caps, uint16_t backend);
bool decodeHelloAck(const std::vector<uint8_t>& payload, uint32_t& version, uint32_t& caps, uint16_t& backend);

std::vector<uint8_t> encodeOpen(const std::string& url, const std::string& userAgent);
bool decodeOpen(const std::vector<uint8_t>& payload, std::string& url, std::string& userAgent);

std::vector<uint8_t> encodeOpened(uint32_t width, uint32_t height, uint64_t durationMs, uint16_t backend);
bool decodeOpened(const std::vector<uint8_t>& payload, uint32_t& width, uint32_t& height,
                  uint64_t& durationMs, uint16_t& backend);

std::vector<uint8_t> encodeSeek(int64_t ms);
bool decodeSeek(const std::vector<uint8_t>& payload, int64_t& ms);

std::vector<uint8_t> encodeRate(int32_t milli);
bool decodeRate(const std::vector<uint8_t>& payload, int32_t& milli);

std::vector<uint8_t> encodeError(int32_t code, const std::string& message);
bool decodeError(const std::vector<uint8_t>& payload, int32_t& code, std::string& message);

std::vector<uint8_t> encodeEnded(uint32_t epoch);
bool decodeEnded(const std::vector<uint8_t>& payload, uint32_t& epoch);

struct FrameMeta {
    uint32_t epoch = 0;
    uint64_t ptsMs = 0;
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t format = 1;  // 1 = BGRA8888, top-down, stride = width * 4
    uint32_t stride = 0;
};

constexpr uint32_t kFrameFormatBgra = 1;
constexpr size_t kFrameMetaSize = 4 + 8 + 4 + 4 + 4 + 4;

std::vector<uint8_t> encodeFrame(const FrameMeta& meta, const uint8_t* pixels, size_t pixelBytes);
bool decodeFrameHeader(const std::vector<uint8_t>& payload, FrameMeta& meta, const uint8_t*& pixels, size_t& pixelBytes);
bool validateFrameMeta(const FrameMeta& meta, size_t pixelBytes);

bool writeMessage(std::ostream& out, MsgType type, uint32_t reqId, const uint8_t* payload, size_t len);
bool writeMessage(std::ostream& out, MsgType type, uint32_t reqId, const std::vector<uint8_t>& payload);

ReadStatus readMessage(std::istream& in, Header& header, std::vector<uint8_t>& payload);

// Clip URL / user-agent validation and log redaction.
enum class UrlVerdict {
    Ok,
    Empty,
    TooLong,
    NotHttps,
    UserInfo,
    BadHost,
    PrivateHost,
    BadPort,
    BadChars,
};

UrlVerdict validateClipUrl(const std::string& url, std::string* hostOut = nullptr);
bool validateUserAgent(const std::string& userAgent);

/** Scheme + host only (never path/query/userinfo), safe to log. */
std::string redactUrl(const std::string& url);
/** Removes anything that looks like a URL query/path from a log/error line. */
std::string redactLogLine(const std::string& line);

/** Parsed https URL used by the Windows downloader (host/path/port). Never logged. */
struct ParsedHttpsUrl {
    std::string host;
    uint16_t port = 443;
    std::string pathAndQuery = "/";
};
bool parseHttpsUrl(const std::string& url, ParsedHttpsUrl& out);

}  // namespace xmv
