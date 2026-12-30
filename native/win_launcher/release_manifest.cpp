#include "release_manifest.h"

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <cstdlib>
#include <map>
#include <memory>

namespace xmusic::manifest {

namespace {

constexpr size_t kMaxManifestBytes = 16 * 1024 * 1024;
constexpr size_t kMaxJsonDepth = 32;
constexpr uint64_t kMaxFileSize = 1024ull * 1024ull * 1024ull;

struct JsonValue {
    enum class Type { Null, Bool, Number, String, Array, Object };
    Type type = Type::Null;
    bool boolean = false;
    double number = 0.0;
    bool numberIsInteger = false;
    int64_t integer = 0;
    std::string text;
    std::vector<JsonValue> array;
    std::map<std::string, JsonValue> object;
};

class JsonReader {
public:
    explicit JsonReader(const std::string& text) : text_(text) {}

    bool parse(JsonValue& out, std::string& error) {
        skipWs();
        if (!parseValue(out, 0, error)) return false;
        skipWs();
        if (pos_ != text_.size()) return fail("trailing data after JSON value", error);
        return true;
    }

private:
    bool fail(const std::string& message, std::string& error) {
        error = message + " at byte " + std::to_string(pos_);
        return false;
    }

    char peek() const { return pos_ < text_.size() ? text_[pos_] : '\0'; }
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
    bool consume(char c) {
        if (pos_ < text_.size() && text_[pos_] == c) {
            ++pos_;
            return true;
        }
        return false;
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
            if (c < 0x20) return fail("unescaped control character", error);
            if (c != '\\') {
                out.push_back(static_cast<char>(c));
                continue;
            }
            if (pos_ >= text_.size()) return fail("unterminated escape", error);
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
                    if (!parseHex4(cp)) return fail("invalid unicode escape", error);
                    if (cp >= 0xD800 && cp <= 0xDBFF) {
                        if (pos_ + 2 > text_.size() || text_[pos_] != '\\' || text_[pos_ + 1] != 'u') {
                            return fail("unpaired surrogate", error);
                        }
                        pos_ += 2;
                        uint32_t low = 0;
                        if (!parseHex4(low) || low < 0xDC00 || low > 0xDFFF) return fail("invalid surrogate", error);
                        cp = 0x10000 + ((cp - 0xD800) << 10) + (low - 0xDC00);
                    } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
                        return fail("unpaired surrogate", error);
                    }
                    appendUtf8(out, cp);
                    break;
                }
                default: return fail("invalid escape", error);
            }
        }
        return fail("unterminated string", error);
    }
    bool parseNumber(JsonValue& out, std::string& error) {
        size_t start = pos_;
        if (peek() == '-') ++pos_;
        if (pos_ >= text_.size()) return fail("invalid number", error);
        if (text_[pos_] == '0') {
            ++pos_;
        } else if (text_[pos_] >= '1' && text_[pos_] <= '9') {
            while (pos_ < text_.size() && std::isdigit(static_cast<unsigned char>(text_[pos_]))) ++pos_;
        } else {
            return fail("invalid number", error);
        }
        bool integer = true;
        if (peek() == '.') {
            integer = false;
            ++pos_;
            if (pos_ >= text_.size() || !std::isdigit(static_cast<unsigned char>(text_[pos_]))) {
                return fail("invalid fraction", error);
            }
            while (pos_ < text_.size() && std::isdigit(static_cast<unsigned char>(text_[pos_]))) ++pos_;
        }
        if (peek() == 'e' || peek() == 'E') {
            integer = false;
            ++pos_;
            if (peek() == '+' || peek() == '-') ++pos_;
            if (pos_ >= text_.size() || !std::isdigit(static_cast<unsigned char>(text_[pos_]))) {
                return fail("invalid exponent", error);
            }
            while (pos_ < text_.size() && std::isdigit(static_cast<unsigned char>(text_[pos_]))) ++pos_;
        }
        std::string token = text_.substr(start, pos_ - start);
        out.type = JsonValue::Type::Number;
        char* end = nullptr;
        out.number = std::strtod(token.c_str(), &end);
        if (end == token.c_str() || *end != '\0') return fail("invalid number", error);
        if (integer) {
            out.numberIsInteger = true;
            char* iend = nullptr;
            errno = 0;
            long long parsed = std::strtoll(token.c_str(), &iend, 10);
            if (errno == 0 && iend != token.c_str() && *iend == '\0') {
                out.integer = static_cast<int64_t>(parsed);
            } else {
                out.numberIsInteger = false;
            }
        }
        return true;
    }
    bool parseValue(JsonValue& out, size_t depth, std::string& error) {
        if (depth > kMaxJsonDepth) return fail("JSON nesting too deep", error);
        skipWs();
        char c = peek();
        if (c == '"') {
            out.type = JsonValue::Type::String;
            return parseString(out.text, error);
        }
        if (c == '{') {
            ++pos_;
            out.type = JsonValue::Type::Object;
            skipWs();
            if (consume('}')) return true;
            for (;;) {
                skipWs();
                std::string key;
                if (!parseString(key, error)) return false;
                skipWs();
                if (!consume(':')) return fail("expected ':'", error);
                JsonValue value;
                if (!parseValue(value, depth + 1, error)) return false;
                if (out.object.find(key) != out.object.end()) return fail("duplicate object key: " + key, error);
                out.object.emplace(key, std::move(value));
                skipWs();
                if (consume(',')) continue;
                if (consume('}')) return true;
                return fail("expected ',' or '}'", error);
            }
        }
        if (c == '[') {
            ++pos_;
            out.type = JsonValue::Type::Array;
            skipWs();
            if (consume(']')) return true;
            for (;;) {
                JsonValue value;
                if (!parseValue(value, depth + 1, error)) return false;
                out.array.push_back(std::move(value));
                skipWs();
                if (consume(',')) continue;
                if (consume(']')) return true;
                return fail("expected ',' or ']'", error);
            }
        }
        if (text_.compare(pos_, 4, "true") == 0) {
            pos_ += 4;
            out.type = JsonValue::Type::Bool;
            out.boolean = true;
            return true;
        }
        if (text_.compare(pos_, 5, "false") == 0) {
            pos_ += 5;
            out.type = JsonValue::Type::Bool;
            out.boolean = false;
            return true;
        }
        if (text_.compare(pos_, 4, "null") == 0) {
            pos_ += 4;
            out.type = JsonValue::Type::Null;
            return true;
        }
        if (c == '-' || std::isdigit(static_cast<unsigned char>(c))) return parseNumber(out, error);
        return fail("unexpected token", error);
    }

    const std::string& text_;
    size_t pos_ = 0;
};

const JsonValue* member(const JsonValue& object, const std::string& key) {
    if (object.type != JsonValue::Type::Object) return nullptr;
    auto it = object.object.find(key);
    return it == object.object.end() ? nullptr : &it->second;
}

bool readString(const JsonValue& object, const std::string& key, bool required, std::string& out, bool& present,
                std::string& error) {
    present = false;
    const JsonValue* value = member(object, key);
    if (!value) {
        if (required) error = "missing required field: " + key;
        return !required;
    }
    if (value->type != JsonValue::Type::String) {
        error = "field must be a string: " + key;
        return false;
    }
    out = value->text;
    present = true;
    return true;
}

bool readUInt(const JsonValue& object, const std::string& key, uint64_t maxValue, uint64_t& out, std::string& error) {
    const JsonValue* value = member(object, key);
    if (!value) {
        error = "missing required field: " + key;
        return false;
    }
    if (value->type != JsonValue::Type::Number || !value->numberIsInteger || value->integer < 0) {
        error = "field must be a non-negative integer: " + key;
        return false;
    }
    if (static_cast<uint64_t>(value->integer) > maxValue) {
        error = "field out of range: " + key;
        return false;
    }
    out = static_cast<uint64_t>(value->integer);
    return true;
}

std::string lowerAscii(std::string value) {
    std::transform(value.begin(), value.end(), value.begin(),
                   [](unsigned char c) { return static_cast<char>(c >= 'A' && c <= 'Z' ? c - 'A' + 'a' : c); });
    return value;
}

bool parseFileEntry(const JsonValue& value, FileEntry& out, std::string& error) {
    if (value.type != JsonValue::Type::Object) {
        error = "file entry must be an object";
        return false;
    }
    bool present = false;
    if (!readString(value, "path", true, out.path, present, error)) return false;
    if (!isSafeArchivePath(out.path)) {
        error = "unsafe archive path: " + out.path;
        return false;
    }
    if (!readString(value, "sha256", true, out.sha256, present, error)) return false;
    if (!isLowerHexSha256(out.sha256)) {
        error = "malformed sha256 for " + out.path;
        return false;
    }
    if (!readUInt(value, "size", kMaxFileSize, out.size, error)) return false;
    return true;
}

bool parseFileArray(const JsonValue& object, const std::string& key, std::vector<FileEntry>& out, std::string& error) {
    const JsonValue* value = member(object, key);
    if (!value || value->type != JsonValue::Type::Array) {
        error = "field must be a JSON array: " + key;
        return false;
    }
    if (value->array.empty()) {
        error = "field must not be empty: " + key;
        return false;
    }
    std::map<std::string, bool> seen;
    for (const JsonValue& item : value->array) {
        FileEntry entry;
        if (!parseFileEntry(item, entry, error)) return false;
        if (!seen.emplace(lowerAscii(entry.path), true).second) {
            error = "duplicate path in " + key + ": " + entry.path;
            return false;
        }
        out.push_back(std::move(entry));
    }
    return true;
}

}  // namespace

bool isLowerHexSha256(const std::string& value) {
    if (value.size() != 64) return false;
    for (char c : value) {
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}

bool isSafeArchivePath(const std::string& path) {
    if (path.empty() || path.size() > 512) return false;
    if (path.front() == '/') return false;
    if (path.size() >= 2 && std::isalpha(static_cast<unsigned char>(path[0])) && path[1] == ':') return false;
    for (unsigned char c : path) {
        if (c == '\\' || c == ':' || c < 0x20 || c == 0x7F) return false;
        bool ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' ||
                  c == '_' || c == '+' || c == '-' || c == '/' || c == ' ';
        if (!ok) return false;
    }
    size_t start = 0;
    for (size_t i = 0; i <= path.size(); ++i) {
        if (i == path.size() || path[i] == '/') {
            std::string segment = path.substr(start, i - start);
            if (segment.empty() || segment == "." || segment == "..") return false;
            start = i + 1;
        }
    }
    return true;
}

bool safeVersionName(const std::string& name) {
    if (name.empty() || name.size() > 96) return false;
    auto alnum = [](unsigned char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    };
    if (!alnum(static_cast<unsigned char>(name.front()))) return false;
    if (name.back() == '.') return false;
    for (unsigned char c : name) {
        if (!alnum(c) && c != '.' && c != '_' && c != '+' && c != '-') return false;
    }
    std::string lower = lowerAscii(name);
    if (lower.size() >= 4 && lower.compare(lower.size() - 4, 4, ".tmp") == 0) return false;
    std::string base = lower.substr(0, lower.find('.'));
    if (base == "con" || base == "prn" || base == "aux" || base == "nul") return false;
    if (base.size() == 4 && (base.compare(0, 3, "com") == 0 || base.compare(0, 3, "lpt") == 0) &&
        base[3] >= '1' && base[3] <= '9') {
        return false;
    }
    return true;
}

bool parseReleaseManifest(const std::string& text, ReleaseManifest& out, std::string& error) {
    out = ReleaseManifest{};
    error.clear();
    if (text.empty() || text.size() > kMaxManifestBytes) {
        error = "manifest is empty or exceeds size limit";
        return false;
    }
    JsonValue root;
    JsonReader reader(text);
    if (!reader.parse(root, error)) return false;
    if (root.type != JsonValue::Type::Object) {
        error = "manifest root must be a JSON object";
        return false;
    }
    uint64_t schema = 0;
    if (!readUInt(root, "schemaVersion", 1, schema, error) || schema != 1) {
        if (error.empty()) error = "manifest schemaVersion must be 1";
        return false;
    }
    out.schemaVersion = 1;
    bool present = false;
    if (!readString(root, "kind", true, out.kind, present, error)) return false;
    if (out.kind != "full") {
        error = "manifest kind must be 'full'";
        return false;
    }
    if (!readString(root, "version", true, out.version, present, error)) return false;
    if (!safeVersionName(out.version)) {
        error = "manifest version is not a safe version name";
        return false;
    }

    const JsonValue* runtime = member(root, "runtime");
    if (!runtime || runtime->type != JsonValue::Type::Object) {
        error = "manifest runtime must be an object";
        return false;
    }
    if (!readString(*runtime, "path", true, out.runtimePath, present, error)) return false;
    if (out.runtimePath != "runtime") {
        error = "manifest runtime.path must be runtime";
        return false;
    }
    if (!readString(*runtime, "entrypoint", true, out.runtimeEntrypoint, present, error)) return false;
    if (out.runtimeEntrypoint != "runtime/bin/javaw.exe") {
        error = "manifest runtime.entrypoint must be runtime/bin/javaw.exe";
        return false;
    }
    if (!readString(*runtime, "sha256", true, out.runtimeSha256, present, error)) return false;
    if (!isLowerHexSha256(out.runtimeSha256)) {
        error = "manifest runtime.sha256 is malformed";
        return false;
    }

    const JsonValue* app = member(root, "app");
    if (!app || app->type != JsonValue::Type::Object) {
        error = "manifest app must be an object";
        return false;
    }
    if (!readString(*app, "path", true, out.appPath, present, error)) return false;
    if (!readString(*app, "argFile", true, out.appArgFile, present, error)) return false;
    if (!parseFileArray(*app, "files", out.appFiles, error)) return false;

    const JsonValue* launcher = member(root, "launcher");
    if (!launcher || launcher->type != JsonValue::Type::Object) {
        error = "manifest launcher must be an object";
        return false;
    }
    if (!readString(*launcher, "path", true, out.launcherPath, present, error)) return false;
    if (out.launcherPath != "xMusic.exe") {
        error = "manifest launcher.path must be xMusic.exe";
        return false;
    }
    if (!readString(*launcher, "sha256", true, out.launcherSha256, present, error)) return false;
    if (!isLowerHexSha256(out.launcherSha256)) {
        error = "manifest launcher.sha256 is malformed";
        return false;
    }
    if (!readUInt(*launcher, "size", kMaxFileSize, out.launcherSize, error)) return false;

    const JsonValue* uninstaller = member(root, "uninstaller");
    if (uninstaller) {
        if (uninstaller->type != JsonValue::Type::Object) {
            error = "manifest uninstaller must be an object";
            return false;
        }
        std::string path;
        if (!readString(*uninstaller, "path", true, path, present, error)) return false;
        if (path != "Uninstall xMusic.exe") {
            error = "manifest uninstaller.path must be 'Uninstall xMusic.exe'";
            return false;
        }
        if (!readString(*uninstaller, "sha256", true, out.uninstallerSha256, present, error)) return false;
        if (!isLowerHexSha256(out.uninstallerSha256)) {
            error = "manifest uninstaller.sha256 is malformed";
            return false;
        }
        if (!readUInt(*uninstaller, "size", kMaxFileSize, out.uninstallerSize, error)) return false;
        out.hasUninstaller = true;
    }
    const JsonValue* icon = member(root, "icon");
    if (icon) {
        if (icon->type != JsonValue::Type::Object) {
            error = "manifest icon must be an object";
            return false;
        }
        std::string path;
        if (!readString(*icon, "path", true, path, present, error)) return false;
        if (path != "xmusic.ico") {
            error = "manifest icon.path must be xmusic.ico";
            return false;
        }
        if (!readString(*icon, "sha256", true, out.iconSha256, present, error)) return false;
        if (!isLowerHexSha256(out.iconSha256)) {
            error = "manifest icon.sha256 is malformed";
            return false;
        }
        if (!readUInt(*icon, "size", kMaxFileSize, out.iconSize, error)) return false;
        out.hasIcon = true;
    }

    if (!parseFileArray(root, "files", out.files, error)) return false;
    return true;
}

bool parseVersionManifest(const std::string& text, VersionManifest& out, std::string& error) {
    out = VersionManifest{};
    error.clear();
    if (text.empty() || text.size() > kMaxManifestBytes) {
        error = "version manifest is empty or exceeds size limit";
        return false;
    }
    JsonValue root;
    JsonReader reader(text);
    if (!reader.parse(root, error)) return false;
    if (root.type != JsonValue::Type::Object) {
        error = "version manifest root must be a JSON object";
        return false;
    }
    uint64_t schema = 0;
    if (!readUInt(root, "schemaVersion", 1, schema, error) || schema != 1) {
        if (error.empty()) error = "version manifest schemaVersion must be 1";
        return false;
    }
    out.schemaVersion = 1;
    bool present = false;
    if (!readString(root, "version", true, out.version, present, error)) return false;
    if (!safeVersionName(out.version)) {
        error = "version manifest version is not safe";
        return false;
    }
    if (!parseFileArray(root, "files", out.files, error)) return false;
    for (const FileEntry& entry : out.files) {
        if (!isSafeArchivePath(entry.path)) {
            error = "unsafe version manifest file path: " + entry.path;
            return false;
        }
    }
    return true;
}

std::string serializeVersionManifest(const VersionManifest& manifest) {
    auto escape = [](const std::string& value) {
        std::string out;
        for (char c : value) {
            if (c == '"' || c == '\\') out.push_back('\\');
            out.push_back(c);
        }
        return out;
    };
    std::vector<FileEntry> sorted = manifest.files;
    std::sort(sorted.begin(), sorted.end(), [](const FileEntry& a, const FileEntry& b) { return a.path < b.path; });
    std::string out = "{\"schemaVersion\":1,\"version\":\"" + escape(manifest.version) + "\",\"files\":[";
    for (size_t i = 0; i < sorted.size(); ++i) {
        if (i > 0) out += ",";
        out += "{\"path\":\"" + escape(sorted[i].path) + "\",\"sha256\":\"" + sorted[i].sha256 +
               "\",\"size\":" + std::to_string(sorted[i].size) + "}";
    }
    out += "]}\n";
    return out;
}

bool validateManifestAppEntries(const ReleaseManifest& manifest, const std::string& version, std::string& error) {
    if (manifest.version != version) {
        error = "manifest version does not match requested version";
        return false;
    }
    if (!safeVersionName(version)) {
        error = "invalid version name";
        return false;
    }
    const std::string expectedPath = "versions/" + version + "/app";
    const std::string expectedArg = expectedPath + "/jvmArgs.txt";
    if (manifest.appPath != expectedPath) {
        error = "manifest app.path does not match version";
        return false;
    }
    if (manifest.appArgFile != expectedArg) {
        error = "manifest app.argFile does not match version";
        return false;
    }
    if (manifest.appFiles.empty()) {
        error = "manifest app.files is empty";
        return false;
    }
    const std::string prefix = expectedPath + "/";
    std::map<std::string, bool> seen;
    bool hasArg = false;
    for (const FileEntry& entry : manifest.appFiles) {
        if (!isSafeArchivePath(entry.path)) {
            error = "unsafe app file path: " + entry.path;
            return false;
        }
        if (entry.path.compare(0, prefix.size(), prefix) != 0 || entry.path.size() <= prefix.size()) {
            error = "app file is outside versions/<version>/app: " + entry.path;
            return false;
        }
        if (!seen.emplace(lowerAscii(entry.path), true).second) {
            error = "duplicate app file path: " + entry.path;
            return false;
        }
        if (entry.path == expectedArg) hasArg = true;
    }
    if (!hasArg) {
        error = "manifest app.files does not include jvmArgs.txt";
        return false;
    }
    return true;
}

}  // namespace xmusic::manifest
