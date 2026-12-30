#include "protocol.h"

#include <algorithm>
#include <cctype>
#include <cstring>
#include <limits>

namespace xmv {

namespace {

void appendLe16(std::vector<uint8_t>& out, uint16_t v) {
    out.push_back(static_cast<uint8_t>(v & 0xff));
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xff));
}

void appendLe32(std::vector<uint8_t>& out, uint32_t v) {
    out.push_back(static_cast<uint8_t>(v & 0xff));
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xff));
    out.push_back(static_cast<uint8_t>((v >> 16) & 0xff));
    out.push_back(static_cast<uint8_t>((v >> 24) & 0xff));
}

void appendLe64(std::vector<uint8_t>& out, uint64_t v) {
    for (int i = 0; i < 8; ++i) out.push_back(static_cast<uint8_t>((v >> (8 * i)) & 0xff));
}

uint16_t readLe16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0] | (static_cast<uint16_t>(p[1]) << 8));
}

uint32_t readLe32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

uint64_t readLe64(const uint8_t* p) {
    uint64_t v = 0;
    for (int i = 0; i < 8; ++i) v |= static_cast<uint64_t>(p[i]) << (8 * i);
    return v;
}

std::string lowerAscii(std::string s) {
    for (char& c : s) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return s;
}

bool startsWith(const std::string& s, const std::string& prefix) {
    return s.size() >= prefix.size() && s.compare(0, prefix.size(), prefix) == 0;
}

bool isDigit(char c) { return c >= '0' && c <= '9'; }

bool parseIpv4(const std::string& host, uint8_t out[4]) {
    int part = 0;
    int value = 0;
    bool any = false;
    for (char c : host) {
        if (isDigit(c)) {
            value = value * 10 + (c - '0');
            if (value > 255) return false;
            any = true;
        } else if (c == '.') {
            if (!any || part >= 3) return false;
            out[part++] = static_cast<uint8_t>(value);
            value = 0;
            any = false;
        } else {
            return false;
        }
    }
    if (!any || part != 3) return false;
    out[3] = static_cast<uint8_t>(value);
    return true;
}

bool hostLooksNumeric(const std::string& host) {
    if (host.empty()) return false;
    for (char c : host) {
        if (!isDigit(c) && c != '.') return false;
    }
    return true;
}

bool isPrivateIpv4(const uint8_t ip[4]) {
    if (ip[0] == 0 || ip[0] == 10 || ip[0] == 127) return true;
    if (ip[0] == 169 && ip[1] == 254) return true;
    if (ip[0] == 172 && ip[1] >= 16 && ip[1] <= 31) return true;
    if (ip[0] == 192 && ip[1] == 168) return true;
    if (ip[0] == 100 && ip[1] >= 64 && ip[1] <= 127) return true;
    if (ip[0] == 198 && (ip[1] == 18 || ip[1] == 19)) return true;
    if (ip[0] == 192 && ip[1] == 0 && ip[2] == 0) return true;
    return false;
}

bool isPrivateHostname(const std::string& host) {
    if (host == "localhost") return true;
    static const char* suffixes[] = {".localhost", ".local", ".internal", ".lan", ".home.arpa"};
    for (const char* suffix : suffixes) {
        size_t n = std::strlen(suffix);
        if (host.size() >= n && host.compare(host.size() - n, n, suffix) == 0) return true;
    }
    return false;
}

}  // namespace

void ByteWriter::putU8(uint8_t v) { data_.push_back(v); }

void ByteWriter::putU16(uint16_t v) { appendLe16(data_, v); }

void ByteWriter::putU32(uint32_t v) { appendLe32(data_, v); }

void ByteWriter::putU64(uint64_t v) { appendLe64(data_, v); }

void ByteWriter::putI32(int32_t v) { appendLe32(data_, static_cast<uint32_t>(v)); }

void ByteWriter::putI64(int64_t v) { appendLe64(data_, static_cast<uint64_t>(v)); }

bool ByteWriter::putString16(const std::string& s) {
    if (s.size() > 0xffffu) return false;
    putU16(static_cast<uint16_t>(s.size()));
    data_.insert(data_.end(), s.begin(), s.end());
    return true;
}

bool ByteWriter::putBytes(const uint8_t* data, size_t len) {
    if (len > maxPayloadForType(MsgType::Frame)) return false;
    data_.insert(data_.end(), data, data + len);
    return true;
}

bool ByteReader::require(size_t n) {
    if (!ok_ || n > size_ - pos_) {
        ok_ = false;
        return false;
    }
    return true;
}

uint8_t ByteReader::u8() {
    if (!require(1)) return 0;
    return data_[pos_++];
}

uint16_t ByteReader::u16() {
    if (!require(2)) return 0;
    uint16_t v = readLe16(data_ + pos_);
    pos_ += 2;
    return v;
}

uint32_t ByteReader::u32() {
    if (!require(4)) return 0;
    uint32_t v = readLe32(data_ + pos_);
    pos_ += 4;
    return v;
}

uint64_t ByteReader::u64() {
    if (!require(8)) return 0;
    uint64_t v = readLe64(data_ + pos_);
    pos_ += 8;
    return v;
}

int32_t ByteReader::i32() { return static_cast<int32_t>(u32()); }

int64_t ByteReader::i64() { return static_cast<int64_t>(u64()); }

std::string ByteReader::string16(size_t maxLen) {
    uint16_t len = u16();
    if (!ok_ || len > maxLen || !require(len)) {
        ok_ = false;
        return {};
    }
    std::string s(reinterpret_cast<const char*>(data_ + pos_), len);
    pos_ += len;
    return s;
}

bool ByteReader::skip(size_t len) {
    if (!require(len)) return false;
    pos_ += len;
    return true;
}

uint32_t maxPayloadForType(MsgType type) {
    if (type == MsgType::Frame) return kMaxFramePayload;
    return kMaxControlPayload;
}

bool isKnownMessageType(MsgType type) {
    switch (type) {
        case MsgType::Hello:
        case MsgType::Open:
        case MsgType::Play:
        case MsgType::Pause:
        case MsgType::Seek:
        case MsgType::SetRate:
        case MsgType::Ping:
        case MsgType::Close:
        case MsgType::HelloAck:
        case MsgType::Opened:
        case MsgType::Ok:
        case MsgType::Pong:
        case MsgType::Error:
        case MsgType::Frame:
        case MsgType::Ended:
            return true;
    }
    return false;
}

std::vector<uint8_t> encodeHello(uint32_t version, uint32_t flags) {
    ByteWriter w;
    w.putU32(version);
    w.putU32(flags);
    return w.take();
}

bool decodeHello(const std::vector<uint8_t>& payload, uint32_t& version, uint32_t& flags) {
    ByteReader r(payload.data(), payload.size());
    version = r.u32();
    flags = r.u32();
    return r.ok() && r.atEnd();
}

std::vector<uint8_t> encodeHelloAck(uint32_t version, uint32_t caps, uint16_t backend) {
    ByteWriter w;
    w.putU32(version);
    w.putU32(caps);
    w.putU16(backend);
    w.putU16(0);
    return w.take();
}

bool decodeHelloAck(const std::vector<uint8_t>& payload, uint32_t& version, uint32_t& caps, uint16_t& backend) {
    ByteReader r(payload.data(), payload.size());
    version = r.u32();
    caps = r.u32();
    backend = r.u16();
    r.u16();
    return r.ok() && r.atEnd();
}

std::vector<uint8_t> encodeOpen(const std::string& url, const std::string& userAgent) {
    ByteWriter w;
    w.putString16(url);
    w.putString16(userAgent);
    return w.take();
}

bool decodeOpen(const std::vector<uint8_t>& payload, std::string& url, std::string& userAgent) {
    ByteReader r(payload.data(), payload.size());
    url = r.string16(kMaxUrlLength);
    userAgent = r.string16(kMaxUserAgentLength);
    return r.ok() && r.atEnd();
}

std::vector<uint8_t> encodeOpened(uint32_t width, uint32_t height, uint64_t durationMs, uint16_t backend) {
    ByteWriter w;
    w.putU32(width);
    w.putU32(height);
    w.putU64(durationMs);
    w.putU16(backend);
    w.putU16(0);
    return w.take();
}

bool decodeOpened(const std::vector<uint8_t>& payload, uint32_t& width, uint32_t& height,
                  uint64_t& durationMs, uint16_t& backend) {
    ByteReader r(payload.data(), payload.size());
    width = r.u32();
    height = r.u32();
    durationMs = r.u64();
    backend = r.u16();
    r.u16();
    return r.ok() && r.atEnd();
}

std::vector<uint8_t> encodeSeek(int64_t ms) {
    ByteWriter w;
    w.putI64(ms);
    return w.take();
}

bool decodeSeek(const std::vector<uint8_t>& payload, int64_t& ms) {
    ByteReader r(payload.data(), payload.size());
    ms = r.i64();
    return r.ok() && r.atEnd();
}

std::vector<uint8_t> encodeRate(int32_t milli) {
    ByteWriter w;
    w.putI32(milli);
    return w.take();
}

bool decodeRate(const std::vector<uint8_t>& payload, int32_t& milli) {
    ByteReader r(payload.data(), payload.size());
    milli = r.i32();
    return r.ok() && r.atEnd();
}

std::vector<uint8_t> encodeError(int32_t code, const std::string& message) {
    ByteWriter w;
    w.putI32(code);
    std::string bounded = message.substr(0, 200);
    if (!w.putString16(bounded)) {
        w = ByteWriter();
        w.putI32(code);
        w.putString16("error");
    }
    return w.take();
}

bool decodeError(const std::vector<uint8_t>& payload, int32_t& code, std::string& message) {
    ByteReader r(payload.data(), payload.size());
    code = r.i32();
    message = r.string16(512);
    return r.ok() && r.atEnd();
}

std::vector<uint8_t> encodeEnded(uint32_t epoch) {
    ByteWriter w;
    w.putU32(epoch);
    return w.take();
}

bool decodeEnded(const std::vector<uint8_t>& payload, uint32_t& epoch) {
    ByteReader r(payload.data(), payload.size());
    epoch = r.u32();
    return r.ok() && r.atEnd();
}

bool validateFrameMeta(const FrameMeta& meta, size_t pixelBytes) {
    if (meta.width == 0 || meta.height == 0 || meta.width > kMaxFrameDimension ||
        meta.height > kMaxFrameDimension) {
        return false;
    }
    if (meta.format != kFrameFormatBgra) return false;
    uint64_t expectedStride = static_cast<uint64_t>(meta.width) * 4u;
    if (meta.stride != expectedStride) return false;
    uint64_t expectedBytes = expectedStride * meta.height;
    if (expectedBytes != pixelBytes) return false;
    if (expectedBytes > kMaxOutputFrameBytes) return false;
    return true;
}

std::vector<uint8_t> encodeFrame(const FrameMeta& meta, const uint8_t* pixels, size_t pixelBytes) {
    if (pixels == nullptr || !validateFrameMeta(meta, pixelBytes)) return {};
    ByteWriter w;
    if (kFrameMetaSize + pixelBytes > kMaxFramePayload) return {};
    w.putU32(meta.epoch);
    w.putU64(meta.ptsMs);
    w.putU32(meta.width);
    w.putU32(meta.height);
    w.putU32(meta.format);
    w.putU32(meta.stride);
    w.putBytes(pixels, pixelBytes);
    return w.take();
}

bool decodeFrameHeader(const std::vector<uint8_t>& payload, FrameMeta& meta, const uint8_t*& pixels,
                       size_t& pixelBytes) {
    if (payload.size() < kFrameMetaSize) return false;
    ByteReader r(payload.data(), kFrameMetaSize);
    meta.epoch = r.u32();
    meta.ptsMs = r.u64();
    meta.width = r.u32();
    meta.height = r.u32();
    meta.format = r.u32();
    meta.stride = r.u32();
    if (!r.ok()) return false;
    pixelBytes = payload.size() - kFrameMetaSize;
    pixels = payload.data() + kFrameMetaSize;
    return validateFrameMeta(meta, pixelBytes);
}

bool writeMessage(std::ostream& out, MsgType type, uint32_t reqId, const uint8_t* payload, size_t len) {
    if (len > maxPayloadForType(type)) return false;
    out.write(reinterpret_cast<const char*>(kMagic), 4);
    char typeByte = static_cast<char>(type);
    out.write(&typeByte, 1);
    char le[8];
    le[0] = static_cast<char>(reqId & 0xff);
    le[1] = static_cast<char>((reqId >> 8) & 0xff);
    le[2] = static_cast<char>((reqId >> 16) & 0xff);
    le[3] = static_cast<char>((reqId >> 24) & 0xff);
    uint32_t l = static_cast<uint32_t>(len);
    le[4] = static_cast<char>(l & 0xff);
    le[5] = static_cast<char>((l >> 8) & 0xff);
    le[6] = static_cast<char>((l >> 16) & 0xff);
    le[7] = static_cast<char>((l >> 24) & 0xff);
    out.write(le, 8);
    if (len > 0 && payload != nullptr) out.write(reinterpret_cast<const char*>(payload), static_cast<std::streamsize>(len));
    return out.good();
}

bool writeMessage(std::ostream& out, MsgType type, uint32_t reqId, const std::vector<uint8_t>& payload) {
    return writeMessage(out, type, reqId, payload.data(), payload.size());
}

ReadStatus readMessage(std::istream& in, Header& header, std::vector<uint8_t>& payload) {
    uint8_t magic[4] = {};
    in.read(reinterpret_cast<char*>(magic), 4);
    std::streamsize got = in.gcount();
    if (got == 0) return ReadStatus::Eof;
    if (got != 4) return ReadStatus::Truncated;
    if (std::memcmp(magic, kMagic, 4) != 0) return ReadStatus::BadMagic;

    uint8_t rest[9] = {};
    in.read(reinterpret_cast<char*>(rest), 9);
    if (in.gcount() != 9) return ReadStatus::Truncated;
    header.type = static_cast<MsgType>(rest[0]);
    header.reqId = readLe32(rest + 1);
    header.payloadLen = readLe32(rest + 5);
    if (!isKnownMessageType(header.type)) return ReadStatus::BadMagic;
    uint32_t limit = maxPayloadForType(header.type);
    if (header.payloadLen > limit) return ReadStatus::TooLarge;

    payload.resize(header.payloadLen);
    if (header.payloadLen > 0) {
        in.read(reinterpret_cast<char*>(payload.data()), static_cast<std::streamsize>(header.payloadLen));
        if (in.gcount() != static_cast<std::streamsize>(header.payloadLen)) return ReadStatus::Truncated;
    }
    if (!in.good() && !in.eof()) return ReadStatus::IoError;
    return ReadStatus::Ok;
}

UrlVerdict validateClipUrl(const std::string& url, std::string* hostOut) {
    if (url.empty()) return UrlVerdict::Empty;
    if (url.size() > kMaxUrlLength) return UrlVerdict::TooLong;
    for (unsigned char c : url) {
        if (c <= 0x20 || c >= 0x7f || c == '\\') return UrlVerdict::BadChars;
    }
    if (!startsWith(url, "https://")) return UrlVerdict::NotHttps;
    size_t authorityStart = 8;
    size_t authorityEnd = url.find_first_of("/?#", authorityStart);
    if (authorityEnd == std::string::npos) authorityEnd = url.size();
    if (authorityEnd == authorityStart) return UrlVerdict::BadHost;
    std::string authority = url.substr(authorityStart, authorityEnd - authorityStart);
    if (authority.find('@') != std::string::npos) return UrlVerdict::UserInfo;
    if (authority.find('[') != std::string::npos || authority.find(']') != std::string::npos) {
        return UrlVerdict::BadHost;  // clip hosts are DNS names; do not widen to literal IPv6
    }
    std::string host = authority;
    size_t colon = authority.rfind(':');
    if (colon != std::string::npos) {
        host = authority.substr(0, colon);
        std::string port = authority.substr(colon + 1);
        if (port.empty() || port.size() > 5) return UrlVerdict::BadPort;
        uint32_t value = 0;
        for (char c : port) {
            if (!isDigit(c)) return UrlVerdict::BadPort;
            value = value * 10 + static_cast<uint32_t>(c - '0');
        }
        if (value == 0 || value > 65535) return UrlVerdict::BadPort;
    }
    if (host.empty() || host.size() > 253) return UrlVerdict::BadHost;
    std::string lower = lowerAscii(host);
    if (lower.front() == '.' || lower.back() == '.' || lower.find("..") != std::string::npos) {
        return UrlVerdict::BadHost;
    }
    if (lower.find('.') == std::string::npos) return UrlVerdict::BadHost;
    for (size_t i = 0; i < lower.size(); ++i) {
        char c = lower[i];
        bool ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.';
        if (!ok) return UrlVerdict::BadHost;
        if (c == '-' && (i == 0 || i + 1 == lower.size() || lower[i - 1] == '.' || lower[i + 1] == '.')) {
            return UrlVerdict::BadHost;
        }
    }
    if (isPrivateHostname(lower)) return UrlVerdict::PrivateHost;
    if (hostLooksNumeric(lower)) {
        uint8_t ip[4];
        if (!parseIpv4(lower, ip)) return UrlVerdict::BadHost;
        if (isPrivateIpv4(ip)) return UrlVerdict::PrivateHost;
    }
    if (hostOut != nullptr) *hostOut = lower;
    return UrlVerdict::Ok;
}

bool validateUserAgent(const std::string& userAgent) {
    if (userAgent.empty() || userAgent.size() > kMaxUserAgentLength) return false;
    for (unsigned char c : userAgent) {
        if (c < 0x20 || c == 0x7f) return false;
    }
    return true;
}

bool parseHttpsUrl(const std::string& url, ParsedHttpsUrl& out) {
    if (validateClipUrl(url) != UrlVerdict::Ok) return false;
    size_t authorityStart = 8;
    size_t authorityEnd = url.find_first_of("/?#", authorityStart);
    if (authorityEnd == std::string::npos) authorityEnd = url.size();
    std::string authority = url.substr(authorityStart, authorityEnd - authorityStart);
    size_t colon = authority.rfind(':');
    if (colon != std::string::npos) {
        out.host = lowerAscii(authority.substr(0, colon));
        uint32_t port = 0;
        for (char c : authority.substr(colon + 1)) port = port * 10 + static_cast<uint32_t>(c - '0');
        out.port = static_cast<uint16_t>(port);
    } else {
        out.host = lowerAscii(authority);
        out.port = 443;
    }
    if (authorityEnd >= url.size()) {
        out.pathAndQuery = "/";
    } else if (url[authorityEnd] == '#') {
        out.pathAndQuery = "/";
    } else {
        out.pathAndQuery = url.substr(authorityEnd);
        size_t hash = out.pathAndQuery.find('#');
        if (hash != std::string::npos) out.pathAndQuery.erase(hash);
        if (out.pathAndQuery.empty() || out.pathAndQuery[0] == '?') out.pathAndQuery = "/" + out.pathAndQuery;
    }
    return true;
}

std::string redactUrl(const std::string& url) {
    size_t scheme = url.find("://");
    if (scheme == std::string::npos) return "<redacted>";
    size_t authorityStart = scheme + 3;
    size_t authorityEnd = url.find_first_of("/?#", authorityStart);
    if (authorityEnd == std::string::npos) authorityEnd = url.size();
    std::string authority = url.substr(authorityStart, authorityEnd - authorityStart);
    size_t at = authority.rfind('@');
    if (at != std::string::npos) authority.erase(0, at + 1);
    return url.substr(0, scheme + 3) + authority + "/...";
}

std::string redactLogLine(const std::string& line) {
    std::string out;
    size_t i = 0;
    while (i < line.size()) {
        size_t https = line.find("https://", i);
        size_t http = line.find("http://", i);
        size_t next = std::min(https, http);
        if (next == std::string::npos) {
            out.append(line, i, std::string::npos);
            break;
        }
        out.append(line, i, next - i);
        size_t end = next;
        while (end < line.size() && line[end] != ' ' && line[end] != '\n' && line[end] != '\r' &&
               line[end] != '\t' && line[end] != '"' && line[end] != '\'') {
            ++end;
        }
        out.append(redactUrl(line.substr(next, end - next)));
        i = end;
    }
    return out;
}

}  // namespace xmv
