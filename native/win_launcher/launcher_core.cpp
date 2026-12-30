#include "launcher_core.h"

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <limits>
#include <map>
#include <system_error>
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
#include <fcntl.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

#include "release_manifest.h"
#include "sha256.h"

namespace xmusic::launcher {

namespace {

bool isAsciiAlphaNum(unsigned char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
}

bool isAsciiDigit(unsigned char c) { return c >= '0' && c <= '9'; }

// ---------------------------------------------------------------------------------------------------------
// Strict, bounded JSON reader for current.json
// ---------------------------------------------------------------------------------------------------------

class JsonParser {
public:
    explicit JsonParser(const std::string& text) : text_(text) {}

    bool parseCurrent(CurrentState& out, std::string& error) {
        skipWs();
        if (!consume('{')) return fail("expected top-level object", error);
        skipWs();
        if (consume('}')) {
            // Empty object parses; runLauncher rejects it as missing version and recovers.
        } else {
            for (;;) {
                skipWs();
                std::string key;
                if (!parseString(key, error)) return false;
                skipWs();
                if (!consume(':')) return fail("expected ':' after object key", error);
                skipWs();
                if (key == "version" || key == "previous" || key == "rolledBackFrom") {
                    std::string value;
                    if (!parseStringOrNull(value, error)) return false;
                    if (key == "version") {
                        out.version = value;
                    } else if (key == "previous") {
                        out.previous = value;
                    } else {
                        out.rolledBackFrom = value;
                    }
                } else if (key == "pending") {
                    if (!parseBool(out.pending, error)) return false;
                } else if (key == "tries") {
                    int64_t tries = 0;
                    if (!parseInteger64(0, 1000, tries, error)) return false;
                    out.tries = static_cast<int>(tries);
                } else if (key == "started_at") {
                    int64_t started = 0;
                    if (!parseTimestamp(started, error)) return false;
                    out.startedAt = started;
                } else {
                    if (!skipValue(0, error)) return false;
                }
                skipWs();
                if (consume(',')) continue;
                if (consume('}')) break;
                return fail("expected ',' or '}'", error);
            }
        }
        skipWs();
        if (pos_ != text_.size()) return fail("trailing data after JSON object", error);
        return true;
    }

private:
    bool fail(const std::string& message, std::string& error) {
        error = message + " at byte " + std::to_string(pos_);
        return false;
    }

    char peek() const { return pos_ < text_.size() ? text_[pos_] : '\0'; }
    bool consume(char c) {
        if (pos_ < text_.size() && text_[pos_] == c) {
            ++pos_;
            return true;
        }
        return false;
    }
    void skipWs() {
        while (pos_ < text_.size()) {
            char c = text_[pos_];
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                ++pos_;
            } else {
                break;
            }
        }
    }

    static void appendUtf8(std::string& out, uint32_t cp) {
        if (cp <= 0x7F) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FF) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp <= 0xFFFF) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }

    bool parseHex4(uint32_t& out) {
        if (pos_ + 4 > text_.size()) return false;
        uint32_t value = 0;
        for (int i = 0; i < 4; ++i) {
            char c = text_[pos_++];
            uint32_t digit = 0;
            if (c >= '0' && c <= '9') {
                digit = static_cast<uint32_t>(c - '0');
            } else if (c >= 'a' && c <= 'f') {
                digit = static_cast<uint32_t>(c - 'a' + 10);
            } else if (c >= 'A' && c <= 'F') {
                digit = static_cast<uint32_t>(c - 'A' + 10);
            } else {
                return false;
            }
            value = (value << 4) | digit;
        }
        out = value;
        return true;
    }

    bool parseString(std::string& out, std::string& error) {
        out.clear();
        if (!consume('"')) return fail("expected string", error);
        while (pos_ < text_.size()) {
            unsigned char c = static_cast<unsigned char>(text_[pos_++]);
            if (c == '"') return true;
            if (c < 0x20) return fail("unescaped control character in string", error);
            if (c != '\\') {
                out.push_back(static_cast<char>(c));
                continue;
            }
            if (pos_ >= text_.size()) return fail("unterminated escape sequence", error);
            char esc = text_[pos_++];
            switch (esc) {
                case '"': out.push_back('"'); break;
                case '\\': out.push_back('\\'); break;
                case '/': out.push_back('/'); break;
                case 'b': out.push_back('\b'); break;
                case 'f': out.push_back('\f'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                case 'u': {
                    uint32_t cp = 0;
                    if (!parseHex4(cp)) return fail("invalid \\u escape", error);
                    if (cp >= 0xD800 && cp <= 0xDBFF) {
                        if (pos_ + 2 > text_.size() || text_[pos_] != '\\' || text_[pos_ + 1] != 'u') {
                            return fail("unpaired high surrogate", error);
                        }
                        pos_ += 2;
                        uint32_t low = 0;
                        if (!parseHex4(low) || low < 0xDC00 || low > 0xDFFF) {
                            return fail("invalid low surrogate", error);
                        }
                        cp = 0x10000 + ((cp - 0xD800) << 10) + (low - 0xDC00);
                    } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
                        return fail("unpaired low surrogate", error);
                    }
                    appendUtf8(out, cp);
                    break;
                }
                default: return fail("invalid escape sequence", error);
            }
        }
        return fail("unterminated string", error);
    }

    bool parseStringOrNull(std::string& out, std::string& error) {
        out.clear();
        if (peek() == 'n') {
            if (text_.compare(pos_, 4, "null") != 0) return fail("expected null", error);
            pos_ += 4;
            return true;
        }
        return parseString(out, error);
    }

    bool parseBool(bool& out, std::string& error) {
        if (text_.compare(pos_, 4, "true") == 0) {
            pos_ += 4;
            out = true;
            return true;
        }
        if (text_.compare(pos_, 5, "false") == 0) {
            pos_ += 5;
            out = false;
            return true;
        }
        return fail("expected boolean", error);
    }

    bool parseNumberToken(std::string& token, std::string& error) {
        size_t start = pos_;
        if (peek() == '-') ++pos_;
        if (pos_ >= text_.size()) return fail("invalid number", error);
        if (text_[pos_] == '0') {
            ++pos_;
        } else if (text_[pos_] >= '1' && text_[pos_] <= '9') {
            while (pos_ < text_.size() && isAsciiDigit(static_cast<unsigned char>(text_[pos_]))) ++pos_;
        } else {
            return fail("invalid number", error);
        }
        if (peek() == '.') {
            ++pos_;
            if (pos_ >= text_.size() || !isAsciiDigit(static_cast<unsigned char>(text_[pos_]))) {
                return fail("invalid fraction in number", error);
            }
            while (pos_ < text_.size() && isAsciiDigit(static_cast<unsigned char>(text_[pos_]))) ++pos_;
        }
        if (peek() == 'e' || peek() == 'E') {
            ++pos_;
            if (peek() == '+' || peek() == '-') ++pos_;
            if (pos_ >= text_.size() || !isAsciiDigit(static_cast<unsigned char>(text_[pos_]))) {
                return fail("invalid exponent in number", error);
            }
            while (pos_ < text_.size() && isAsciiDigit(static_cast<unsigned char>(text_[pos_]))) ++pos_;
        }
        token = text_.substr(start, pos_ - start);
        return true;
    }

    // Parses a JSON number as a finite non-negative integer-valued double within [0, maxValue]. Fractions
    // are accepted only when they do not change the integer value (e.g. "1.0"); started_at timestamps with a
    // fractional part are truncated separately by parseTimestamp().
    bool parseInteger64(int64_t minValue, int64_t maxValue, int64_t& out, std::string& error) {
        std::string token;
        if (!parseNumberToken(token, error)) return false;
        errno = 0;
        char* end = nullptr;
        double value = std::strtod(token.c_str(), &end);
        if (end == token.c_str() || *end != '\0' || errno == ERANGE || !std::isfinite(value)) {
            return fail("number out of range", error);
        }
        if (value < static_cast<double>(minValue) || value > static_cast<double>(maxValue)) {
            return fail("number out of range", error);
        }
        if (std::trunc(value) != value) return fail("expected integer", error);
        out = static_cast<int64_t>(value);
        return true;
    }

    bool parseTimestamp(int64_t& out, std::string& error) {
        std::string token;
        if (!parseNumberToken(token, error)) return false;
        if (!token.empty() && token[0] == '-') return fail("started_at must be non-negative", error);
        errno = 0;
        char* end = nullptr;
        double value = std::strtod(token.c_str(), &end);
        constexpr double kMaxTimestamp = 9007199254740991.0;  // 2^53 - 1, exact in JSON tooling
        if (end == token.c_str() || *end != '\0' || errno == ERANGE || !std::isfinite(value) || value < 0.0 ||
            value > kMaxTimestamp) {
            return fail("started_at out of range", error);
        }
        out = static_cast<int64_t>(value);  // legacy Python wrote time.time(); truncate fractional seconds
        return true;
    }

    bool skipValue(int depth, std::string& error) {
        if (depth > 16) return fail("JSON nesting too deep", error);
        skipWs();
        char c = peek();
        if (c == '"') {
            std::string ignored;
            return parseString(ignored, error);
        }
        if (c == '{') {
            ++pos_;
            skipWs();
            if (consume('}')) return true;
            for (;;) {
                skipWs();
                std::string key;
                if (!parseString(key, error)) return false;
                skipWs();
                if (!consume(':')) return fail("expected ':'", error);
                if (!skipValue(depth + 1, error)) return false;
                skipWs();
                if (consume(',')) continue;
                if (consume('}')) return true;
                return fail("expected ',' or '}'", error);
            }
        }
        if (c == '[') {
            ++pos_;
            skipWs();
            if (consume(']')) return true;
            for (;;) {
                if (!skipValue(depth + 1, error)) return false;
                skipWs();
                if (consume(',')) continue;
                if (consume(']')) return true;
                return fail("expected ',' or ']'", error);
            }
        }
        if (text_.compare(pos_, 4, "true") == 0) {
            pos_ += 4;
            return true;
        }
        if (text_.compare(pos_, 5, "false") == 0) {
            pos_ += 5;
            return true;
        }
        if (text_.compare(pos_, 4, "null") == 0) {
            pos_ += 4;
            return true;
        }
        if (c == '-' || isAsciiDigit(static_cast<unsigned char>(c))) {
            std::string ignored;
            return parseNumberToken(ignored, error);
        }
        return fail("unexpected token", error);
    }

    const std::string& text_;
    size_t pos_ = 0;
};

std::string jsonEscape(const std::string& value) {
    std::string out;
    out.reserve(value.size() + 8);
    static const char* kHex = "0123456789abcdef";
    for (unsigned char c : value) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    out += "\\u00";
                    out.push_back(kHex[(c >> 4) & 0xF]);
                    out.push_back(kHex[c & 0xF]);
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    return out;
}

// Numeric-aware comparison so 1.0.10 > 1.0.9; falls back to lexicographic comparison for non-numeric parts.
int compareVersions(const std::string& a, const std::string& b) {
    size_t ia = 0;
    size_t ib = 0;
    while (ia < a.size() && ib < b.size()) {
        bool da = isAsciiDigit(static_cast<unsigned char>(a[ia]));
        bool db = isAsciiDigit(static_cast<unsigned char>(b[ib]));
        if (da && db) {
            size_t ea = ia;
            while (ea < a.size() && isAsciiDigit(static_cast<unsigned char>(a[ea]))) ++ea;
            size_t eb = ib;
            while (eb < b.size() && isAsciiDigit(static_cast<unsigned char>(b[eb]))) ++eb;
            size_t za = ia;
            while (za + 1 < ea && a[za] == '0') ++za;
            size_t zb = ib;
            while (zb + 1 < eb && b[zb] == '0') ++zb;
            size_t la = ea - za;
            size_t lb = eb - zb;
            if (la != lb) return la < lb ? -1 : 1;
            int cmp = a.compare(za, la, b, zb, lb);
            if (cmp != 0) return cmp < 0 ? -1 : 1;
            ia = ea;
            ib = eb;
        } else {
            if (a[ia] != b[ib]) return a[ia] < b[ib] ? -1 : 1;
            ++ia;
            ++ib;
        }
    }
    if (ia < a.size()) return 1;
    if (ib < b.size()) return -1;
    return 0;
}

std::filesystem::path currentJsonPath(const std::filesystem::path& root) { return root / "current.json"; }

std::filesystem::path childPath(const std::filesystem::path& parent, const std::string& utf8Name) {
    return parent / std::filesystem::u8path(utf8Name);
}

uint64_t nextTempNonce() {
    static std::atomic<uint64_t> counter{0};
    uint64_t tick = static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch())
            .count());
    return (tick << 16) ^ (++counter);
}

bool writeStateAtomic(FileSystem& fs, const std::filesystem::path& currentPath, const CurrentState& state,
                      std::string& error) {
    if (fs.isRegularFile(currentPath)) {
        // Existing state is a plain regular file; okay to replace atomically.
    } else {
        // Either missing, or a link/directory: refuse to replace non-plain state.
        std::string probeError;
        std::string ignored;
        if (fs.readFileCapped(currentPath, 1, ignored, probeError) != ReadStatus::NotFound) {
            error = "current.json exists but is not a plain regular file";
            return false;
        }
    }
    const std::string data = serializeCurrentJson(state);
    std::filesystem::path tmp;
    bool created = false;
    for (int attempt = 0; attempt < 8 && !created; ++attempt) {
        const std::string name = currentPath.filename().u8string() + "." + std::to_string(nextTempNonce()) + ".tmp";
        tmp = currentPath.parent_path() / std::filesystem::u8path(name);
        std::string createError;
        if (fs.writeFileExclusive(tmp, data, createError)) {
            created = true;
        } else if (!fs.isRegularFile(tmp)) {
            error = createError;
            return false;
        }
    }
    if (!created) {
        error = "cannot create unique temporary state file";
        return false;
    }
    if (!fs.atomicReplace(tmp, currentPath, error)) {
        std::string ignored;
        fs.removeFile(tmp, ignored);
        return false;
    }
    return true;
}

class ScopedInstallLock {
public:
    ScopedInstallLock(FileSystem& fs, std::filesystem::path root, std::string& error)
        : fs_(fs), root_(std::move(root)) {
        acquired_ = fs_.acquireInstallLock(root_, error);
    }
    ~ScopedInstallLock() { release(); }
    void release() {
        if (acquired_) {
            fs_.releaseInstallLock(root_);
            acquired_ = false;
        }
    }
    bool ok() const { return acquired_; }
    ScopedInstallLock(const ScopedInstallLock&) = delete;
    ScopedInstallLock& operator=(const ScopedInstallLock&) = delete;

private:
    FileSystem& fs_;
    std::filesystem::path root_;
    bool acquired_ = false;
};

struct RecoveryOutcome {
    bool found = false;
    CurrentState state;
    std::string error;
};

RecoveryOutcome recoverState(FileSystem& fs, const std::filesystem::path& root, int64_t nowSeconds) {
    RecoveryOutcome result;
    const std::filesystem::path versionsDir = root / "versions";
    if (!fs.isDirectory(versionsDir)) {
        result.error = "versions directory is missing or not a plain directory";
        return result;
    }
    std::vector<DirEntry> entries;
    std::string listError;
    if (!fs.listDirectory(versionsDir, entries, listError)) {
        result.error = "cannot enumerate versions: " + listError;
        return result;
    }
    struct Candidate {
        std::string name;
        int64_t mtimeSeconds;
    };
    std::vector<Candidate> candidates;
    for (const DirEntry& entry : entries) {
        if (entry.isLink || !entry.isDirectory) continue;
        if (!isSafeVersionName(entry.name)) continue;
        std::string reason;
        if (!isCompleteVersion(fs, root, entry.name, reason)) continue;
        candidates.push_back({entry.name, entry.mtimeSeconds});
    }
    if (candidates.empty()) {
        result.error = "no complete version directory found";
        return result;
    }
    std::sort(candidates.begin(), candidates.end(), [](const Candidate& x, const Candidate& y) {
        if (x.mtimeSeconds != y.mtimeSeconds) return x.mtimeSeconds > y.mtimeSeconds;
        int cmp = compareVersions(x.name, y.name);
        if (cmp != 0) return cmp > 0;
        return x.name > y.name;
    });
    result.found = true;
    result.state.version = candidates[0].name;
    result.state.previous = candidates.size() > 1 ? candidates[1].name : std::string();
    result.state.pending = false;
    result.state.tries = 0;
    result.state.startedAt = nowSeconds;
    result.state.rolledBackFrom.clear();
    return result;
}

LaunchResult launchSelected(FileSystem& fs, ProcessRunner& runner, const std::filesystem::path& root,
                            const std::string& version, const std::vector<std::string>& forwardedArgs,
                            LaunchResult result) {
    result.targetVersion = version;
    std::string reason;
    if (!isSafeVersionName(version) || !isCompleteVersion(fs, root, version, reason)) {
        result.exitCode = kExitNoLaunchableVersion;
        result.error = "selected version is not launchable: " + reason;
        return result;
    }
    const std::filesystem::path appDir = root / "versions" / version / "app";
    const std::filesystem::path argFile = appDir / "jvmArgs.txt";
    const std::filesystem::path runtimeExe = root / "runtime" / "bin" / "javaw.exe";

    ProcessSpec spec;
    spec.executable = runtimeExe;
    spec.workingDirectory = appDir;
    spec.installRoot = root;
    spec.launchVersion = version;
    spec.args.push_back("@" + argFile.u8string());
    for (const std::string& arg : forwardedArgs) spec.args.push_back(arg);

    LaunchOutcome outcome = runner.run(spec);
    if (!outcome.launched) {
        result.exitCode = kExitProcessFailed;
        result.error = outcome.error.empty() ? "failed to start runtime process" : outcome.error;
        return result;
    }
    result.exitCode = outcome.exitCode;
    return result;
}

}  // namespace

bool isOwnedVersionStagingName(const std::string& name) {
    if (name.size() < 3 || name.front() != '.') return false;
    std::string suffix = name.substr(name.size() - 4);
    for (char& c : suffix) {
        if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A');
    }
    if (suffix != ".TMP") return false;
    const std::string middle = name.substr(1, name.size() - 1 - 4);
    if (middle.empty() || middle.front() < '0' || middle.front() > '9') return false;
    return isSafeVersionName(middle);
}

bool isSafeVersionName(const std::string& name) {
    if (name.empty() || name.size() > 96) return false;
    if (!isAsciiAlphaNum(static_cast<unsigned char>(name.front()))) return false;
    if (name.back() == '.') return false;
    for (unsigned char c : name) {
        bool ok = isAsciiAlphaNum(c) || c == '.' || c == '_' || c == '+' || c == '-';
        if (!ok) return false;
    }
    // Staging directories (e.g. ".<ver>.tmp" or "<ver>.tmp") are never runnable versions.
    if (name.size() >= 4) {
        std::string suffix = name.substr(name.size() - 4);
        for (char& c : suffix) {
            if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A');
        }
        if (suffix == ".TMP") return false;
    }
    std::string base = name.substr(0, name.find('.'));
    for (char& c : base) {
        if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A');
    }
    if (base == "CON" || base == "PRN" || base == "AUX" || base == "NUL") return false;
    if (base.size() == 4 && (base.compare(0, 3, "COM") == 0 || base.compare(0, 3, "LPT") == 0) &&
        base[3] >= '1' && base[3] <= '9') {
        return false;
    }
    return true;
}

bool parseCurrentJson(const std::string& text, CurrentState& out, std::string& error) {
    out = CurrentState{};
    error.clear();
    if (text.size() > MAX_CURRENT_JSON_BYTES) {
        error = "current.json exceeds size limit";
        return false;
    }
    std::string body = text;
    if (body.size() >= 3 && static_cast<unsigned char>(body[0]) == 0xEF &&
        static_cast<unsigned char>(body[1]) == 0xBB && static_cast<unsigned char>(body[2]) == 0xBF) {
        body.erase(0, 3);
    }
    JsonParser parser(body);
    return parser.parseCurrent(out, error);
}

std::string serializeCurrentJson(const CurrentState& state) {
    std::string out;
    out.reserve(160 + state.version.size() + state.previous.size() + state.rolledBackFrom.size());
    out += "{\"version\":\"";
    out += jsonEscape(state.version);
    out += "\",\"previous\":\"";
    out += jsonEscape(state.previous);
    out += "\",\"pending\":";
    out += state.pending ? "true" : "false";
    out += ",\"tries\":";
    out += std::to_string(state.tries);
    out += ",\"started_at\":";
    out += std::to_string(state.startedAt);
    out += ",\"rolledBackFrom\":\"";
    out += jsonEscape(state.rolledBackFrom);
    out += "\"}\n";
    return out;
}

PendingDecision decidePendingAttempt(const CurrentState& current, bool previousUsable, int64_t nowSeconds) {
    PendingDecision decision;
    decision.next = current;
    if (!current.pending) return decision;

    const bool separated =
        current.tries <= 0 || current.startedAt <= 0 || nowSeconds - current.startedAt > ATTEMPT_GAP_S;
    if (!separated) {
        // Quick relaunches within the gap belong to the same attempt: no rewrite and no rollback even if the
        // previous version happened to become available or the counter already exceeded the threshold.
        return decision;
    }
    decision.next.tries = current.tries <= 0 ? 1 : current.tries + 1;
    decision.next.startedAt = nowSeconds;
    decision.stateChanged = true;

    if (decision.next.tries > MAX_TRIES_BEFORE_ROLLBACK) {
        if (previousUsable) {
            decision.rollback = true;
            decision.next.rolledBackFrom = current.version;
            decision.next.version = current.previous;
            decision.next.previous.clear();
            decision.next.pending = false;
            decision.next.tries = 0;
            decision.next.startedAt = nowSeconds;
            decision.stateChanged = true;
        } else {
            // Keep trying the pending version and retry rollback on a later separated launch. Cap the stored
            // counter so a permanently missing previous version cannot overflow it.
            decision.rollbackUnavailable = true;
            if (decision.next.tries > MAX_TRIES_BEFORE_ROLLBACK + 1) {
                decision.next.tries = MAX_TRIES_BEFORE_ROLLBACK + 1;
            }
        }
    }
    return decision;
}

namespace {

std::string trimAscii(const std::string& value) {
    size_t begin = 0;
    size_t end = value.size();
    while (begin < end && (value[begin] == ' ' || value[begin] == '\t' || value[begin] == '\r' || value[begin] == '\n')) {
        ++begin;
    }
    while (end > begin &&
           (value[end - 1] == ' ' || value[end - 1] == '\t' || value[end - 1] == '\r' || value[end - 1] == '\n')) {
        --end;
    }
    return value.substr(begin, end - begin);
}

std::string unquoteWholeValue(const std::string& value) {
    if (value.size() >= 2 && value.front() == '"' && value.back() == '"') {
        return value.substr(1, value.size() - 2);
    }
    return value;
}

bool startsWithAscii(const std::string& value, const std::string& prefix) {
    return value.size() >= prefix.size() && value.compare(0, prefix.size(), prefix) == 0;
}

bool endsWithAscii(const std::string& value, const std::string& suffix) {
    return value.size() >= suffix.size() && value.compare(value.size() - suffix.size(), suffix.size(), suffix) == 0;
}

struct JvmArgsStructure {
    std::vector<std::string> classpathEntries;
    bool needsXcore = false;
    bool needsSmtc = false;
    bool hasMainEntry = false;
};

bool parseJvmArgsStructure(const std::string& content, JvmArgsStructure& out, std::string& error) {
    out = JvmArgsStructure{};
    std::vector<std::string> lines;
    size_t start = 0;
    for (size_t i = 0; i <= content.size(); ++i) {
        if (i == content.size() || content[i] == '\n') {
            lines.push_back(trimAscii(content.substr(start, i - start)));
            start = i + 1;
        }
    }
    bool expectingClasspath = false;
    auto addClasspath = [&](const std::string& raw) -> bool {
        const std::string value = unquoteWholeValue(raw);
        if (value.empty()) {
            error = "empty classpath";
            return false;
        }
        size_t entryStart = 0;
        for (size_t i = 0; i <= value.size(); ++i) {
            if (i == value.size() || value[i] == ';') {
                const std::string entry = value.substr(entryStart, i - entryStart);
                if (entry.empty()) {
                    error = "empty classpath entry";
                    return false;
                }
                out.classpathEntries.push_back(entry);
                entryStart = i + 1;
            }
        }
        return true;
    };
    for (const std::string& line : lines) {
        if (line.empty()) continue;
        const std::string option = unquoteWholeValue(line);
        if (expectingClasspath) {
            if (!addClasspath(option)) return false;
            expectingClasspath = false;
            continue;
        }
        if (option == "-cp" || option == "-classpath") {
            expectingClasspath = true;
            continue;
        }
        if (startsWithAscii(option, "-cp=")) {
            if (!addClasspath(option.substr(4))) return false;
            continue;
        }
        if (startsWithAscii(option, "-classpath=")) {
            if (!addClasspath(option.substr(11))) return false;
            continue;
        }
        if (option == "-Dxmusic.xcore.dir=.") out.needsXcore = true;
        if (option == "-Dxmusic.smtc.dir=.") out.needsSmtc = true;
        if (!option.empty() && option.front() != '-' && endsWithAscii(option, "MainKt")) out.hasMainEntry = true;
    }
    if (expectingClasspath) {
        error = "classpath option has no value";
        return false;
    }
    return true;
}

bool collectPlainRelativeFiles(FileSystem& fs, const std::filesystem::path& base, const std::filesystem::path& current,
                               const std::string& prefix, std::vector<std::string>& files, std::string& error,
                               size_t& visited) {
    if (++visited > 50000) {
        error = "app tree is too large";
        return false;
    }
    std::vector<DirEntry> entries;
    if (!fs.listDirectory(current, entries, error)) return false;
    for (const DirEntry& entry : entries) {
        if (entry.isLink) {
            error = "link/reparse point in app tree: " + entry.name;
            return false;
        }
        const std::filesystem::path child = childPath(current, entry.name);
        const std::string rel = prefix.empty() ? entry.name : prefix + "/" + entry.name;
        if (entry.isDirectory) {
            if (!collectPlainRelativeFiles(fs, base, child, rel, files, error, visited)) return false;
        } else if (fs.isRegularFile(child)) {
            files.push_back(rel);
        } else {
            error = "unsupported entry in app tree: " + rel;
            return false;
        }
    }
    return true;
}

bool validateVersionManifestFile(FileSystem& fs, const std::filesystem::path& root, const std::string& version,
                                 const std::filesystem::path& appDir, const std::vector<std::string>& appFiles,
                                 std::string& reason) {
    const std::filesystem::path versionManifest = root / "versions" / std::filesystem::u8path(version) /
                                                   "version-manifest.json";
    {
        std::string probe;
        std::string probeError;
        ReadStatus probeStatus = fs.readFileCapped(versionManifest, 1, probe, probeError);
        if (probeStatus == ReadStatus::NotFound) return true;
    }
    if (!fs.isRegularFile(versionManifest)) {
        reason = "versions/" + version + "/version-manifest.json is not a plain regular file";
        return false;
    }
    std::string raw;
    std::string readError;
    if (fs.readFileCapped(versionManifest, MAX_MANIFEST_BYTES, raw, readError) != ReadStatus::Ok) {
        reason = "version-manifest.json cannot be read: " + readError;
        return false;
    }
    manifest::VersionManifest parsed;
    std::string parseError;
    if (!manifest::parseVersionManifest(raw, parsed, parseError)) {
        reason = "version-manifest.json is invalid: " + parseError;
        return false;
    }
    if (parsed.version != version) {
        reason = "version-manifest.json version does not match version directory";
        return false;
    }
    std::map<std::string, manifest::FileEntry> expected;
    for (const manifest::FileEntry& entry : parsed.files) {
        expected[entry.path] = entry;
        const std::filesystem::path actual = appDir / std::filesystem::u8path(entry.path);
        if (!fs.isRegularFile(actual)) {
            reason = "version-manifest file is missing: " + entry.path;
            return false;
        }
        std::string hash;
        uint64_t size = 0;
        std::string hashError;
        if (!fs.hashFileSha256(actual, 1024ull * 1024ull * 1024ull, hash, size, hashError)) {
            reason = "cannot hash version-manifest file " + entry.path + ": " + hashError;
            return false;
        }
        if (size != entry.size || hash != entry.sha256) {
            reason = "version-manifest hash/size mismatch for " + entry.path;
            return false;
        }
    }
    if (expected.size() != appFiles.size()) {
        reason = "version-manifest inventory does not match app files on disk";
        return false;
    }
    for (const std::string& rel : appFiles) {
        if (expected.find(rel) == expected.end()) {
            reason = "version-manifest is missing app file: " + rel;
            return false;
        }
    }
    return true;
}

bool validateVersionAgainstManifest(FileSystem& fs, const std::filesystem::path& root, const std::string& version,
                                    const std::filesystem::path& appDir, std::string& reason) {
    const std::filesystem::path manifestPath = root / "manifest.json";
    if (!fs.isRegularFile(manifestPath)) {
        if (fs.isDirectory(manifestPath)) {
            reason = "manifest.json is not a plain regular file";
            return false;
        }
        return true;
    }
    std::string raw;
    std::string readError;
    ReadStatus status = fs.readFileCapped(manifestPath, MAX_MANIFEST_BYTES, raw, readError);
    if (status != ReadStatus::Ok) {
        reason = "manifest.json cannot be read: " + readError;
        return false;
    }
    manifest::ReleaseManifest manifestValue;
    std::string parseError;
    if (!manifest::parseReleaseManifest(raw, manifestValue, parseError)) {
        reason = "manifest.json is invalid: " + parseError;
        return false;
    }
    if (manifestValue.version != version) return true;  // manifest describes another version (e.g. rollback target)
    if (!manifest::validateManifestAppEntries(manifestValue, version, parseError)) {
        reason = "manifest app inventory is invalid: " + parseError;
        return false;
    }
    std::map<std::string, bool> listed;
    const std::string prefix = "versions/" + version + "/app/";
    for (const manifest::FileEntry& entry : manifestValue.appFiles) {
        const std::string rel = entry.path.substr(prefix.size());
        listed[rel] = true;
        const std::filesystem::path actual = appDir / std::filesystem::u8path(rel);
        if (!fs.isRegularFile(actual)) {
            reason = "manifest app file is missing: " + entry.path;
            return false;
        }
        std::string hash;
        uint64_t size = 0;
        std::string hashError;
        if (!fs.hashFileSha256(actual, 1024ull * 1024ull * 1024ull, hash, size, hashError)) {
            reason = "cannot hash app file " + entry.path + ": " + hashError;
            return false;
        }
        if (size != entry.size || hash != entry.sha256) {
            reason = "manifest hash/size mismatch for " + entry.path;
            return false;
        }
    }
    std::vector<std::string> actualFiles;
    std::string walkError;
    size_t visited = 0;
    if (!collectPlainRelativeFiles(fs, appDir, appDir, "", actualFiles, walkError, visited)) {
        reason = walkError;
        return false;
    }
    if (actualFiles.size() != listed.size()) {
        reason = "manifest app inventory does not match files on disk";
        return false;
    }
    for (const std::string& rel : actualFiles) {
        if (listed.find(rel) == listed.end()) {
            reason = "unlisted file in app directory: " + rel;
            return false;
        }
    }
    return true;
}

std::string versionIdentityKey(const std::string& version) {
#ifdef _WIN32
    std::string key = version;
    for (char& c : key) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return key;
#else
    return version;
#endif
}

}  // namespace

bool validateInstallMarker(FileSystem& fs, const std::filesystem::path& root, std::string& error) {
    error.clear();
    const std::filesystem::path marker = root / INSTALL_MARKER_NAME;
    if (!fs.isRegularFile(marker)) {
        error = "installation ownership marker is missing or not a plain regular file";
        return false;
    }
    std::string content;
    std::string readError;
    ReadStatus status = fs.readFileCapped(marker, 4096, content, readError);
    if (status != ReadStatus::Ok) {
        error = "cannot read installation ownership marker: " + readError;
        return false;
    }
    if (content != INSTALL_MARKER_CONTENT) {
        error = "installation ownership marker content is invalid";
        return false;
    }
    return true;
}

bool isCompleteVersion(FileSystem& fs, const std::filesystem::path& root, const std::string& version,
                       std::string& reason) {
    if (!isSafeVersionName(version)) {
        reason = "unsafe version name";
        return false;
    }
    if (!fs.isDirectory(root / "versions")) {
        reason = "versions directory missing or not a plain directory";
        return false;
    }
    const std::filesystem::path versionDir = root / "versions" / version;
    if (!fs.isDirectory(versionDir)) {
        reason = "version directory missing or not a plain directory";
        return false;
    }
    const std::filesystem::path appDir = versionDir / "app";
    if (!fs.isDirectory(appDir)) {
        reason = "app directory missing or not a plain directory";
        return false;
    }
    const std::filesystem::path argFile = appDir / "jvmArgs.txt";
    if (!fs.isRegularFile(argFile)) {
        reason = "jvmArgs.txt missing or not a regular file";
        return false;
    }
    std::string content;
    std::string readError;
    ReadStatus status = fs.readFileCapped(argFile, MAX_JVM_ARGS_BYTES, content, readError);
    if (status == ReadStatus::TooLarge) {
        reason = "jvmArgs.txt exceeds size limit";
        return false;
    }
    if (status != ReadStatus::Ok) {
        reason = "cannot read jvmArgs.txt: " + readError;
        return false;
    }
    std::string argsError;
    if (!validateJvmArgsText(content, argsError)) {
        reason = "jvmArgs.txt is invalid: " + argsError;
        return false;
    }
    JvmArgsStructure structure;
    if (!parseJvmArgsStructure(content, structure, argsError)) {
        reason = "jvmArgs.txt structure is invalid: " + argsError;
        return false;
    }
    if (!structure.hasMainEntry) {
        reason = "jvmArgs.txt has no MainKt entry point";
        return false;
    }
    for (const std::string& entry : structure.classpathEntries) {
        const std::filesystem::path entryPath = appDir / std::filesystem::u8path(entry);
        if (endsWithAscii(entry, ".jar") || endsWithAscii(entry, ".JAR")) {
            if (!fs.isRegularFile(entryPath)) {
                reason = "referenced classpath jar is missing: " + entry;
                return false;
            }
        } else if (!fs.isRegularFile(entryPath) && !fs.isDirectory(entryPath)) {
            reason = "referenced classpath entry is missing: " + entry;
            return false;
        }
    }
    if (structure.needsXcore && !fs.isRegularFile(appDir / "xcore.dll")) {
        reason = "jvmArgs.txt references xcore dir but xcore.dll is missing";
        return false;
    }
    if (structure.needsSmtc && !fs.isRegularFile(appDir / "win_smtc.dll")) {
        reason = "jvmArgs.txt references smtc dir but win_smtc.dll is missing";
        return false;
    }
    std::vector<std::string> appFiles;
    std::string walkError;
    size_t visited = 0;
    if (!collectPlainRelativeFiles(fs, appDir, appDir, "", appFiles, walkError, visited)) {
        reason = walkError;
        return false;
    }
    if (!validateVersionManifestFile(fs, root, version, appDir, appFiles, reason)) return false;
    if (!validateVersionAgainstManifest(fs, root, version, appDir, reason)) return false;
    reason.clear();
    return true;
}

LaunchResult runLauncher(const std::filesystem::path& installRoot,
                         const std::vector<std::string>& forwardedArgs, LauncherDependencies& deps) {
    LaunchResult result;
    FileSystem& fs = deps.fs;
    const std::filesystem::path root = installRoot;
    const std::filesystem::path runtimeDir = root / "runtime";
    const std::filesystem::path runtimeBin = runtimeDir / "bin";
    const std::filesystem::path runtimeExe = runtimeBin / "javaw.exe";
    // The install root itself is the trusted anchor and may be reached through a user-created junction; all
    // components below it (runtime, bin, javaw.exe, versions/, versions/<v>/, app/, argfile) must be plain.
    if (!fs.isDirectory(runtimeDir) || !fs.isDirectory(runtimeBin) || !fs.isRegularFile(runtimeExe)) {
        result.exitCode = kExitInstallLayout;
        result.error = "install layout is invalid: runtime/bin/javaw.exe is missing";
        return result;
    }
    std::string markerError;
    if (!validateInstallMarker(fs, root, markerError)) {
        result.exitCode = kExitInstallLayout;
        result.error = "install layout is invalid: " + markerError;
        return result;
    }
    std::string lockError;
    ScopedInstallLock lock(fs, root, lockError);
    if (!lock.ok()) {
        result.exitCode = kExitStateWriteFailed;
        result.error = "cannot acquire installation lock: " + lockError;
        return result;
    }

    const std::filesystem::path currentPath = currentJsonPath(root);
    CurrentState state;
    bool stateUsable = false;
    std::string problem;

    if (!fs.isRegularFile(currentPath)) {
        problem = "current.json is missing or not a regular file";
    } else {
        std::string raw;
        std::string readError;
        ReadStatus status = fs.readFileCapped(currentPath, MAX_CURRENT_JSON_BYTES, raw, readError);
        if (status == ReadStatus::Ok) {
            CurrentState parsed;
            std::string parseError;
            if (!parseCurrentJson(raw, parsed, parseError)) {
                problem = "current.json parse error: " + parseError;
            } else {
                std::string reason;
                if (isSafeVersionName(parsed.version) && isCompleteVersion(fs, root, parsed.version, reason)) {
                    state = parsed;
                    stateUsable = true;
                } else {
                    problem = "current version is not complete or invalid: " +
                              (reason.empty() ? std::string("invalid version name") : reason);
                }
            }
        } else if (status == ReadStatus::TooLarge) {
            problem = "current.json exceeds size limit";
        } else if (status == ReadStatus::NotFound) {
            problem = "current.json disappeared while reading";
        } else {
            result.exitCode = kExitStateWriteFailed;
            result.error = "cannot read current.json: " + readError;
            return result;
        }
    }

    if (!stateUsable) {
        RecoveryOutcome recovered = recoverState(fs, root, deps.nowSeconds);
        if (!recovered.found) {
            result.exitCode = kExitNoLaunchableVersion;
            result.error = problem + "; recovery failed: " + recovered.error;
            return result;
        }
        std::string writeError;
        if (!writeStateAtomic(fs, currentPath, recovered.state, writeError)) {
            result.exitCode = kExitStateWriteFailed;
            result.error = "failed to persist recovered current.json: " + writeError;
            return result;
        }
        result.recovered = true;
        lock.release();
        return launchSelected(fs, deps.runner, root, recovered.state.version, forwardedArgs, result);
    }

    CurrentState next = state;
    if (state.pending) {
        std::string previousReason;
        const bool previousUsable = isSafeVersionName(state.previous) &&
                                    versionIdentityKey(state.previous) != versionIdentityKey(state.version) &&
                                    isCompleteVersion(fs, root, state.previous, previousReason);
        PendingDecision decision = decidePendingAttempt(state, previousUsable, deps.nowSeconds);
        next = decision.next;
        if (decision.rollback) result.rolledBack = true;
        if (decision.stateChanged) {
            std::string writeError;
            if (!writeStateAtomic(fs, currentPath, next, writeError)) {
                result.exitCode = kExitStateWriteFailed;
                result.error = "failed to persist current.json: " + writeError;
                return result;
            }
        }
    }
    lock.release();
    return launchSelected(fs, deps.runner, root, next.version, forwardedArgs, result);
}

namespace {

bool isAsciiLetter(unsigned char c) { return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'); }

std::string trimWhitespace(const std::string& value) {
    size_t begin = 0;
    size_t end = value.size();
    while (begin < end) {
        char c = value[begin];
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            ++begin;
        } else {
            break;
        }
    }
    while (end > begin) {
        char c = value[end - 1];
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            --end;
        } else {
            break;
        }
    }
    return value.substr(begin, end - begin);
}

std::string unquoteWhole(const std::string& value) {
    if (value.size() >= 2 && value.front() == '"' && value.back() == '"') {
        return value.substr(1, value.size() - 2);
    }
    return value;
}

bool isSafeRelativePath(const std::string& value) {
    if (value.empty() || value.size() > 512) return false;
    if (value.front() == '/' || value.front() == '\\') return false;
    if (value.size() >= 2 && isAsciiLetter(static_cast<unsigned char>(value[0])) && value[1] == ':') return false;
    for (unsigned char c : value) {
        if (c < 0x20 || c == 0x7F || c == ':') return false;
        if (c == '"') return false;
    }
    std::string segment;
    for (size_t i = 0; i <= value.size(); ++i) {
        if (i == value.size() || value[i] == '/' || value[i] == '\\') {
            if (segment.empty()) return false;
            if (segment == "..") return false;
            segment.clear();
        } else {
            segment.push_back(value[i]);
        }
    }
    return true;
}

bool startsWith(const std::string& value, const std::string& prefix) {
    return value.size() >= prefix.size() && value.compare(0, prefix.size(), prefix) == 0;
}

bool validateClasspathValue(const std::string& raw, std::string& error) {
    const std::string value = unquoteWhole(trimWhitespace(raw));
    if (value.empty()) {
        error = "jvmArgs.txt has an empty classpath";
        return false;
    }
    size_t start = 0;
    for (size_t i = 0; i <= value.size(); ++i) {
        if (i == value.size() || value[i] == ';') {
            const std::string entry = value.substr(start, i - start);
            if (!isSafeRelativePath(entry)) {
                error = "jvmArgs.txt classpath entry is not a safe relative path: " + entry;
                return false;
            }
            start = i + 1;
        }
    }
    return true;
}

}  // namespace

bool validateJvmArgsText(const std::string& content, std::string& error) {
    error.clear();
    if (content.size() > MAX_JVM_ARGS_BYTES) {
        error = "jvmArgs.txt exceeds size limit";
        return false;
    }
    std::vector<std::string> lines;
    size_t start = 0;
    for (size_t i = 0; i <= content.size(); ++i) {
        if (i == content.size() || content[i] == '\n') {
            lines.push_back(content.substr(start, i - start));
            start = i + 1;
        }
    }
    bool hasNonWhitespace = false;
    bool hasClasspath = false;
    bool expectingClasspathValue = false;
    for (const std::string& rawLine : lines) {
        const std::string line = trimWhitespace(rawLine);
        if (line.empty()) continue;
        hasNonWhitespace = true;
        const std::string option = unquoteWhole(line);
        if (expectingClasspathValue) {
            if (!validateClasspathValue(option, error)) return false;
            expectingClasspathValue = false;
            hasClasspath = true;
            continue;
        }
        if (option == "-cp" || option == "-classpath") {
            expectingClasspathValue = true;
            continue;
        }
        if (startsWith(option, "-cp=") || startsWith(option, "-classpath=")) {
            const size_t eq = option.find('=');
            if (!validateClasspathValue(option.substr(eq + 1), error)) return false;
            hasClasspath = true;
            continue;
        }
        static const char* kPathProperties[] = {
            "-Dxmusic.xcore.dir=",
            "-Dxmusic.smtc.dir=",
            "-Djava.library.path=",
            "-Dcompose.application.resources.dir=",
        };
        bool checkedPathProperty = false;
        for (const char* prefix : kPathProperties) {
            if (startsWith(option, prefix)) {
                checkedPathProperty = true;
                const std::string value = unquoteWhole(option.substr(std::strlen(prefix)));
                if (!isSafeRelativePath(value)) {
                    error = "jvmArgs.txt option " + std::string(prefix) +
                            " must be a safe relative path (got '" + value + "')";
                    return false;
                }
                break;
            }
        }
        (void)checkedPathProperty;
    }
    if (expectingClasspathValue) {
        error = "jvmArgs.txt -cp/-classpath has no value";
        return false;
    }
    if (!hasNonWhitespace) {
        error = "jvmArgs.txt is empty";
        return false;
    }
    if (!hasClasspath) {
        error = "jvmArgs.txt has no -cp/-classpath option";
        return false;
    }
    return true;
}

LayoutValidation validateInstallLayout(FileSystem& fs, const std::filesystem::path& root) {
    LayoutValidation result;
    std::string markerError;
    if (!validateInstallMarker(fs, root, markerError)) {
        result.problems.push_back(markerError);
    }
    if (!fs.isDirectory(root / "runtime")) {
        result.problems.push_back("runtime directory is missing or not a plain directory");
    } else if (!fs.isDirectory(root / "runtime" / "bin")) {
        result.problems.push_back("runtime/bin is missing or not a plain directory");
    } else if (!fs.isRegularFile(root / "runtime" / "bin" / "javaw.exe")) {
        result.problems.push_back("runtime/bin/javaw.exe is missing or not a plain regular file");
    }

    const std::filesystem::path versionsDir = root / "versions";
    bool hasCompleteVersion = false;
    if (!fs.isDirectory(versionsDir)) {
        result.problems.push_back("versions directory is missing or not a plain directory");
    } else {
        std::vector<DirEntry> entries;
        std::string listError;
        if (!fs.listDirectory(versionsDir, entries, listError)) {
            result.problems.push_back("cannot enumerate versions/: " + listError);
        } else {
            for (const DirEntry& entry : entries) {
                if (entry.isLink) {
                    result.problems.push_back("versions/" + entry.name + " is a link or reparse point");
                    continue;
                }
                if (!entry.isDirectory || !isSafeVersionName(entry.name)) continue;
                std::string reason;
                if (isCompleteVersion(fs, root, entry.name, reason)) {
                    hasCompleteVersion = true;
                }
            }
        }
        if (!hasCompleteVersion) {
            result.problems.push_back("versions/ contains no complete version directory");
        }
    }

    const std::filesystem::path currentPath = root / "current.json";
    std::string raw;
    std::string readError;
    ReadStatus status = fs.readFileCapped(currentPath, MAX_CURRENT_JSON_BYTES, raw, readError);
    if (status == ReadStatus::NotFound) {
        result.currentJsonPresent = false;
    } else {
        result.currentJsonPresent = true;
        if (status == ReadStatus::TooLarge) {
            result.problems.push_back("current.json exceeds size limit");
        } else if (status != ReadStatus::Ok) {
            result.problems.push_back("current.json is not readable as a plain regular file: " + readError);
        } else {
            CurrentState state;
            std::string parseError;
            if (!parseCurrentJson(raw, state, parseError)) {
                result.problems.push_back("current.json is invalid: " + parseError);
            } else if (!isSafeVersionName(state.version)) {
                result.problems.push_back("current.json version is not a safe version name");
            } else {
                std::string reason;
                if (!isCompleteVersion(fs, root, state.version, reason)) {
                    result.problems.push_back("current.json selected version is not complete: " + reason);
                } else {
                    result.selectedVersion = state.version;
                    result.currentJsonValid = true;
                    std::string args;
                    std::string argsReadError;
                    if (fs.readFileCapped(root / "versions" / state.version / "app" / "jvmArgs.txt",
                                          MAX_JVM_ARGS_BYTES, args, argsReadError) == ReadStatus::Ok) {
                        std::string argsError;
                        if (!validateJvmArgsText(args, argsError)) {
                            result.problems.push_back("selected version jvmArgs.txt is not relocatable: " + argsError);
                        }
                    }
                }
            }
        }
    }
    result.ok = result.problems.empty();
    return result;
}

ConfirmStartedResult confirmStarted(FileSystem& fs, const std::filesystem::path& root,
                                    const std::string& runningVersion, int64_t nowSeconds) {
    (void)nowSeconds;
    ConfirmStartedResult result;
    std::string markerError;
    if (!validateInstallMarker(fs, root, markerError)) {
        result.error = "installation ownership validation failed: " + markerError;
        return result;
    }
    std::string lockError;
    ScopedInstallLock lock(fs, root, lockError);
    if (!lock.ok()) {
        result.error = "cannot acquire installation lock: " + lockError;
        return result;
    }
    std::string reason;
    if (!isSafeVersionName(runningVersion) || !isCompleteVersion(fs, root, runningVersion, reason)) {
        result.error = "running version is not complete: " + reason;
        return result;
    }
    const std::filesystem::path currentPath = root / "current.json";
    std::string raw;
    std::string readError;
    ReadStatus status = fs.readFileCapped(currentPath, MAX_CURRENT_JSON_BYTES, raw, readError);
    if (status != ReadStatus::Ok) {
        result.error = status == ReadStatus::NotFound ? "current.json is missing"
                                                      : "cannot read current.json: " + readError;
        return result;
    }
    CurrentState state;
    std::string parseError;
    if (!parseCurrentJson(raw, state, parseError)) {
        result.error = "current.json is invalid: " + parseError;
        return result;
    }
    if (versionIdentityKey(state.version) != versionIdentityKey(runningVersion)) {
        result.error = "current.json selects a different version (" + state.version + ")";
        return result;
    }
    if (state.pending || state.tries != 0) {
        CurrentState next = state;
        next.pending = false;
        next.tries = 0;
        std::string writeError;
        if (!writeStateAtomic(fs, currentPath, next, writeError)) {
            result.error = "failed to persist confirmed current.json: " + writeError;
            return result;
        }
        result.stateChanged = true;
        state = next;
    }

    const std::filesystem::path versionsDir = root / "versions";
    if (!fs.isDirectory(versionsDir)) {
        result.ok = true;
        return result;
    }
    std::vector<DirEntry> entries;
    std::string listError;
    if (!fs.listDirectory(versionsDir, entries, listError)) {
        result.error = "cannot enumerate versions/: " + listError;
        result.ok = false;
        return result;
    }
    std::vector<std::string> keep;
    keep.push_back(versionIdentityKey(state.version));
    if (!state.previous.empty()) keep.push_back(versionIdentityKey(state.previous));
    keep.push_back(versionIdentityKey(runningVersion));
    for (const DirEntry& entry : entries) {
        if (entry.isLink || !entry.isDirectory) continue;
        const bool isKeep =
            std::find(keep.begin(), keep.end(), versionIdentityKey(entry.name)) != keep.end();
        if (isKeep) {
            result.keptVersions.push_back(entry.name);
            continue;
        }
        const bool staging = isOwnedVersionStagingName(entry.name);
        if (!staging) {
            // Only complete safe-named versions are pruned; incomplete/unsafe directories are unrelated data.
            std::string reason;
            if (!isSafeVersionName(entry.name) || !isCompleteVersion(fs, root, entry.name, reason)) continue;
        }
        std::string removeError;
        if (fs.removeTree(childPath(versionsDir, entry.name), removeError)) {
            if (staging) {
                result.removedStaging.push_back(entry.name);
            } else {
                result.removedVersions.push_back(entry.name);
            }
        } else {
            // Never claim a failed prune; leave the directory in place and report the first error non-fatally.
            if (result.error.empty()) {
                result.error = "could not prune versions/" + entry.name + ": " + removeError;
            }
        }
    }
    result.ok = true;
    return result;
}

// ---------------------------------------------------------------------------------------------------------
// StdFileSystem
// ---------------------------------------------------------------------------------------------------------

namespace {

bool isLinkLike(const std::filesystem::path& path, std::error_code& ec) {
#ifdef _WIN32
    const DWORD attrs = GetFileAttributesW(path.c_str());
    if (attrs == INVALID_FILE_ATTRIBUTES) {
        ec = std::error_code(static_cast<int>(GetLastError()), std::system_category());
        return false;
    }
    ec.clear();
    return (attrs & FILE_ATTRIBUTE_REPARSE_POINT) != 0;
#else
    std::filesystem::file_status st = std::filesystem::symlink_status(path, ec);
    if (ec) return false;
    return std::filesystem::is_symlink(st);
#endif
}

}  // namespace

bool StdFileSystem::isDirectory(const std::filesystem::path& path) {
    std::error_code ec;
    std::filesystem::file_status st = std::filesystem::symlink_status(path, ec);
    if (ec || !std::filesystem::is_directory(st)) return false;
    std::error_code linkEc;
    if (isLinkLike(path, linkEc)) return false;
    return true;
}

bool StdFileSystem::isRegularFile(const std::filesystem::path& path) {
    std::error_code ec;
    std::filesystem::file_status st = std::filesystem::symlink_status(path, ec);
    if (ec || !std::filesystem::is_regular_file(st)) return false;
    std::error_code linkEc;
    if (isLinkLike(path, linkEc)) return false;
    return true;
}

ReadStatus StdFileSystem::readFileCapped(const std::filesystem::path& path, size_t maxBytes, std::string& out,
                                         std::string& error) {
    out.clear();
    error.clear();
    std::error_code ec;
    std::filesystem::file_status st = std::filesystem::symlink_status(path, ec);
    if (ec) {
        if (ec == std::errc::no_such_file_or_directory) return ReadStatus::NotFound;
        error = ec.message();
        return ReadStatus::Error;
    }
    if (!std::filesystem::exists(st)) return ReadStatus::NotFound;
    if (!std::filesystem::is_regular_file(st)) {
        error = "not a regular file";
        return ReadStatus::Error;
    }
    std::error_code linkEc;
    if (isLinkLike(path, linkEc)) {
        error = "refusing to read link/reparse point";
        return ReadStatus::Error;
    }
    std::uintmax_t size = std::filesystem::file_size(path, ec);
    if (ec) {
        error = ec.message();
        return ReadStatus::Error;
    }
    if (size > maxBytes) return ReadStatus::TooLarge;
    std::ifstream in(path, std::ios::binary);
    if (!in) {
        error = "cannot open file";
        return ReadStatus::Error;
    }
    out.resize(static_cast<size_t>(size));
    if (size > 0) {
        in.read(out.data(), static_cast<std::streamsize>(size));
        if (in.gcount() != static_cast<std::streamsize>(size)) {
            out.clear();
            error = "short read";
            return ReadStatus::Error;
        }
    }
    // Guard against a file that grew between file_size() and read().
    char extra = 0;
    if (in.read(&extra, 1)) {
        out.clear();
        error = "file exceeds size limit";
        return ReadStatus::TooLarge;
    }
    return ReadStatus::Ok;
}

bool StdFileSystem::hashFileSha256(const std::filesystem::path& path, uint64_t maxBytes, std::string& outHex,
                                   uint64_t& outSize, std::string& error) {
    outHex.clear();
    outSize = 0;
    error.clear();
    if (!isRegularFile(path)) {
        error = "not a plain regular file";
        return false;
    }
    std::error_code ec;
    std::uintmax_t size = std::filesystem::file_size(path, ec);
    if (ec) {
        error = ec.message();
        return false;
    }
    if (size > maxBytes) {
        error = "file exceeds size limit";
        return false;
    }
    std::ifstream in(path, std::ios::binary);
    if (!in) {
        error = "cannot open file";
        return false;
    }
    Sha256 hash;
    char buffer[64 * 1024];
    uint64_t total = 0;
    while (in) {
        in.read(buffer, sizeof(buffer));
        std::streamsize got = in.gcount();
        if (got > 0) {
            total += static_cast<uint64_t>(got);
            if (total > maxBytes) {
                error = "file exceeds size limit";
                return false;
            }
            hash.update(buffer, static_cast<size_t>(got));
        }
    }
    if (!in.eof() && in.fail()) {
        error = "read failed";
        return false;
    }
    outSize = total;
    outHex = hash.finalHex();
    return true;
}

bool StdFileSystem::writeFile(const std::filesystem::path& path, const std::string& data, std::string& error) {
    error.clear();
    std::error_code linkEc;
    if (isLinkLike(path, linkEc)) {
        error = "refusing to write link/reparse point";
        return false;
    }
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    if (!out) {
        error = "cannot open file for writing";
        return false;
    }
    if (!data.empty()) out.write(data.data(), static_cast<std::streamsize>(data.size()));
    out.flush();
    if (!out.good()) {
        error = "write failed";
        return false;
    }
    out.close();
    if (!out) {
        error = "close failed";
        return false;
    }
    return true;
}

bool StdFileSystem::writeFileExclusive(const std::filesystem::path& path, const std::string& data,
                                       std::string& error) {
    error.clear();
#ifdef _WIN32
    HANDLE handle = CreateFileW(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW,
                                FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
    if (handle == INVALID_HANDLE_VALUE) {
        error = "CreateFileW(CREATE_NEW) failed: win32 error " + std::to_string(GetLastError());
        return false;
    }
    size_t offset = 0;
    while (offset < data.size()) {
        DWORD chunk = static_cast<DWORD>(std::min<size_t>(data.size() - offset, 1u << 20));
        DWORD written = 0;
        if (!WriteFile(handle, data.data() + offset, chunk, &written, nullptr) || written != chunk) {
            error = "WriteFile failed: win32 error " + std::to_string(GetLastError());
            CloseHandle(handle);
            DeleteFileW(path.c_str());
            return false;
        }
        offset += written;
    }
    if (!FlushFileBuffers(handle)) {
        error = "FlushFileBuffers failed: win32 error " + std::to_string(GetLastError());
        CloseHandle(handle);
        DeleteFileW(path.c_str());
        return false;
    }
    if (!CloseHandle(handle)) {
        error = "CloseHandle failed: win32 error " + std::to_string(GetLastError());
        return false;
    }
    return true;
#else
    int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
    if (fd < 0) {
        error = "open(O_EXCL) failed: " + std::string(std::strerror(errno));
        return false;
    }
    size_t offset = 0;
    while (offset < data.size()) {
        ssize_t written = ::write(fd, data.data() + offset, data.size() - offset);
        if (written <= 0) {
            error = "write failed: " + std::string(std::strerror(errno));
            ::close(fd);
            ::unlink(path.c_str());
            return false;
        }
        offset += static_cast<size_t>(written);
    }
    if (::fsync(fd) != 0) {
        error = "fsync failed: " + std::string(std::strerror(errno));
        ::close(fd);
        ::unlink(path.c_str());
        return false;
    }
    if (::close(fd) != 0) {
        error = "close failed: " + std::string(std::strerror(errno));
        return false;
    }
    return true;
#endif
}

bool StdFileSystem::acquireInstallLock(const std::filesystem::path& root, std::string& error) {
    error.clear();
    if (lockHeld_) {
        error = "installation lock already held";
        return false;
    }
    const std::filesystem::path lockPath = root / INSTALL_LOCK_NAME;
    std::error_code lockLinkEc;
    if (isLinkLike(lockPath, lockLinkEc)) {
        error = "installation lock path is a link/reparse point";
        return false;
    }
    for (int attempt = 0; attempt < 200; ++attempt) {
#ifdef _WIN32
        if (isDirectory(lockPath)) {
            error = "installation lock path is a directory";
            return false;
        }
        HANDLE handle = CreateFileW(lockPath.c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_ALWAYS,
                                    FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
        if (handle != INVALID_HANDLE_VALUE) {
            BY_HANDLE_FILE_INFORMATION info{};
            if (GetFileInformationByHandle(handle, &info) && (info.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT)) {
                CloseHandle(handle);
                error = "installation lock path is a link/reparse point";
                return false;
            }
            lockHandle_ = handle;
            lockPath_ = lockPath;
            lockHeld_ = true;
            return true;
        }
        DWORD err = GetLastError();
        if (err == ERROR_SHARING_VIOLATION || err == ERROR_LOCK_VIOLATION || err == ERROR_ACCESS_DENIED) {
            std::this_thread::sleep_for(std::chrono::milliseconds(25));
            continue;
        }
        error = "cannot open installation lock: win32 error " + std::to_string(err);
        return false;
#else
        if (isDirectory(lockPath)) {
            error = "installation lock path is a directory";
            return false;
        }
        int fd = ::open(lockPath.c_str(), O_RDWR | O_CREAT | O_NOFOLLOW, 0600);
        if (fd < 0) {
            error = "cannot open installation lock: " + std::string(std::strerror(errno));
            return false;
        }
        struct stat st{};
        if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
            ::close(fd);
            error = "installation lock path is not a plain regular file";
            return false;
        }
        if (::flock(fd, LOCK_EX | LOCK_NB) == 0) {
            lockFd_ = fd;
            lockPath_ = lockPath;
            lockHeld_ = true;
            return true;
        }
        int lockErr = errno;
        ::close(fd);
        if (lockErr == EWOULDBLOCK || lockErr == EAGAIN) {
            std::this_thread::sleep_for(std::chrono::milliseconds(25));
            continue;
        }
        error = "cannot lock installation lock: " + std::string(std::strerror(lockErr));
        return false;
#endif
    }
    error = "timed out waiting for installation lock";
    return false;
}

void StdFileSystem::releaseInstallLock(const std::filesystem::path& root) {
    if (!lockHeld_) return;
#ifdef _WIN32
    if (lockHandle_) {
        CloseHandle(static_cast<HANDLE>(lockHandle_));
        lockHandle_ = nullptr;
    }
#else
    if (lockFd_ >= 0) {
        ::flock(lockFd_, LOCK_UN);
        ::close(lockFd_);
        lockFd_ = -1;
    }
#endif
    (void)root;
    lockHeld_ = false;
    lockPath_.clear();
}

bool StdFileSystem::atomicReplace(const std::filesystem::path& tmpPath, const std::filesystem::path& dstPath,
                                  std::string& error) {
    error.clear();
    if (!isRegularFile(tmpPath)) {
        error = "temporary file is missing or not a plain regular file";
        return false;
    }
    std::error_code tmpLinkEc;
    if (isLinkLike(tmpPath, tmpLinkEc)) {
        error = "temporary file is a link/reparse point";
        return false;
    }
    std::error_code dstLinkEc;
    if (isLinkLike(dstPath, dstLinkEc)) {
        error = "refusing to replace link/reparse point destination";
        return false;
    }
    std::error_code dstEc;
    std::filesystem::file_status dstStatus = std::filesystem::symlink_status(dstPath, dstEc);
    if (!dstEc && std::filesystem::exists(dstStatus)) {
        if (std::filesystem::is_symlink(dstStatus)) {
            error = "refusing to replace link/reparse point destination";
            return false;
        }
        if (!std::filesystem::is_regular_file(dstStatus)) {
            error = "destination is not a plain regular file";
            return false;
        }
    }
#ifdef _WIN32
    if (!MoveFileExW(tmpPath.c_str(), dstPath.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
        error = "MoveFileExW failed: win32 error " + std::to_string(GetLastError());
        return false;
    }
    return true;
#else
    if (::rename(tmpPath.c_str(), dstPath.c_str()) != 0) {
        error = std::string("rename failed: ") + std::strerror(errno);
        return false;
    }
    return true;
#endif
}

bool StdFileSystem::removeFile(const std::filesystem::path& path, std::string& error) {
    error.clear();
    std::error_code ec;
    std::filesystem::file_status st = std::filesystem::symlink_status(path, ec);
    if (ec || !std::filesystem::exists(st)) return true;
    std::filesystem::remove(path, ec);
    if (ec) {
        error = ec.message();
        return false;
    }
    return true;
}

bool StdFileSystem::listDirectory(const std::filesystem::path& path, std::vector<DirEntry>& out,
                                  std::string& error) {
    out.clear();
    error.clear();
    if (!isDirectory(path)) {
        error = "not a plain directory";
        return false;
    }
    std::error_code ec;
    std::filesystem::directory_iterator it(path, ec);
    if (ec) {
        error = ec.message();
        return false;
    }
    for (const std::filesystem::directory_entry& entry : it) {
        std::error_code statusEc;
        std::filesystem::file_status st = entry.symlink_status(statusEc);
        if (statusEc) continue;
        std::error_code linkEc;
        const bool isLink = std::filesystem::is_symlink(st) || isLinkLike(entry.path(), linkEc);
        DirEntry item;
        item.name = entry.path().filename().u8string();
        item.isLink = isLink;
        item.isDirectory = std::filesystem::is_directory(st) && !isLink;
        std::error_code timeEc;
        auto ftime = entry.last_write_time(timeEc);
        if (!timeEc) {
            item.mtimeSeconds = static_cast<int64_t>(
                std::chrono::duration_cast<std::chrono::seconds>(ftime.time_since_epoch()).count());
        }
        out.push_back(item);
    }
    return true;
}

namespace {

bool collectPlainTree(const std::filesystem::path& path, std::vector<std::filesystem::path>& dirs,
                      std::vector<std::filesystem::path>& files, std::string& error) {
    std::error_code ec;
    std::filesystem::file_status st = std::filesystem::symlink_status(path, ec);
    if (ec) {
        error = "cannot stat " + path.u8string() + ": " + ec.message();
        return false;
    }
    if (!std::filesystem::exists(st)) return true;
    if (std::filesystem::is_symlink(st)) {
        error = "refusing to remove link: " + path.u8string();
        return false;
    }
    std::error_code linkEc;
    if (isLinkLike(path, linkEc)) {
        error = "refusing to remove link/reparse point: " + path.u8string();
        return false;
    }
    if (std::filesystem::is_directory(st)) {
        dirs.push_back(path);
        std::filesystem::directory_iterator it(path, ec);
        if (ec) {
            error = "cannot list " + path.u8string() + ": " + ec.message();
            return false;
        }
        for (const auto& entry : it) {
            if (!collectPlainTree(entry.path(), dirs, files, error)) return false;
        }
        return true;
    }
    if (std::filesystem::is_regular_file(st)) {
        files.push_back(path);
        return true;
    }
    error = "unsupported filesystem entry: " + path.u8string();
    return false;
}

}  // namespace

bool StdFileSystem::removeTree(const std::filesystem::path& path, std::string& error) {
    error.clear();
    std::vector<std::filesystem::path> dirs;
    std::vector<std::filesystem::path> files;
    if (!collectPlainTree(path, dirs, files, error)) return false;
    for (const auto& file : files) {
        std::error_code ec;
        std::filesystem::remove(file, ec);
        if (ec) {
            error = "cannot remove " + file.u8string() + ": " + ec.message();
            return false;
        }
    }
    for (auto it = dirs.rbegin(); it != dirs.rend(); ++it) {
        std::error_code ec;
        std::filesystem::remove(*it, ec);
        if (ec) {
            error = "cannot remove " + it->u8string() + ": " + ec.message();
            return false;
        }
    }
    return true;
}

}  // namespace xmusic::launcher
