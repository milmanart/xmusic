#include "focus_worker/json.h"

#include <cctype>
#include <limits>

namespace focus_worker {

JsonValue JsonValue::make_null() { return JsonValue(); }

JsonValue JsonValue::make_bool(bool value) {
    JsonValue v;
    v.type = Type::Bool;
    v.bool_value = value;
    return v;
}

JsonValue JsonValue::make_int(int64_t value) {
    JsonValue v;
    v.type = Type::Int;
    v.int_value = value;
    return v;
}

JsonValue JsonValue::make_string(std::string value) {
    JsonValue v;
    v.type = Type::String;
    v.string_value = std::move(value);
    return v;
}

JsonValue JsonValue::make_array() {
    JsonValue v;
    v.type = Type::Array;
    return v;
}

JsonValue JsonValue::make_object() {
    JsonValue v;
    v.type = Type::Object;
    return v;
}

const JsonValue* JsonValue::find(const std::string& key) const {
    if (type != Type::Object) return nullptr;
    for (const auto& entry : object_value) {
        if (entry.first == key) return &entry.second;
    }
    return nullptr;
}

JsonValue* JsonValue::find_mutable(const std::string& key) {
    if (type != Type::Object) return nullptr;
    for (auto& entry : object_value) {
        if (entry.first == key) return &entry.second;
    }
    return nullptr;
}

void JsonValue::set(const std::string& key, JsonValue value) {
    if (type != Type::Object) {
        type = Type::Object;
        object_value.clear();
    }
    for (auto& entry : object_value) {
        if (entry.first == key) {
            entry.second = std::move(value);
            return;
        }
    }
    object_value.emplace_back(key, std::move(value));
}

void JsonValue::push(JsonValue value) {
    if (type != Type::Array) {
        type = Type::Array;
        array_value.clear();
    }
    array_value.push_back(std::move(value));
}

namespace {

constexpr int kMaxArrayItems = 1024;
constexpr int kMaxObjectKeys = 128;
constexpr size_t kMaxInputBytes = 4 * 1024 * 1024;

class Parser {
public:
    Parser(const std::string& text, size_t max_depth, size_t max_string)
        : text_(text), max_depth_(max_depth), max_string_(max_string) {}

    JsonParseResult run() {
        JsonParseResult result;
        if (text_.size() > kMaxInputBytes) {
            result.error = "json too large";
            return result;
        }
        skip_ws();
        if (!parse_value(0, result.value)) {
            result.error = error_.empty() ? "malformed json" : error_;
            return result;
        }
        skip_ws();
        if (pos_ != text_.size()) {
            result.error = "trailing data after json value";
            return result;
        }
        result.ok = true;
        return result;
    }

private:
    bool fail(const char* msg) {
        if (error_.empty()) error_ = msg;
        return false;
    }

    void skip_ws() {
        while (pos_ < text_.size()) {
            const char c = text_[pos_];
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                ++pos_;
            } else {
                break;
            }
        }
    }

    bool consume(char c) {
        if (pos_ >= text_.size() || text_[pos_] != c) return false;
        ++pos_;
        return true;
    }

    bool parse_value(size_t depth, JsonValue& out) {
        if (depth > max_depth_) return fail("json nesting too deep");
        if (pos_ >= text_.size()) return fail("unexpected end of json");
        const char c = text_[pos_];
        if (c == '{') return parse_object(depth, out);
        if (c == '[') return parse_array(depth, out);
        if (c == '"') {
            std::string s;
            if (!parse_string(s)) return false;
            out = JsonValue::make_string(std::move(s));
            return true;
        }
        if (c == 't') {
            if (text_.compare(pos_, 4, "true") != 0) return fail("invalid literal");
            pos_ += 4;
            out = JsonValue::make_bool(true);
            return true;
        }
        if (c == 'f') {
            if (text_.compare(pos_, 5, "false") != 0) return fail("invalid literal");
            pos_ += 5;
            out = JsonValue::make_bool(false);
            return true;
        }
        if (c == 'n') {
            if (text_.compare(pos_, 4, "null") != 0) return fail("invalid literal");
            pos_ += 4;
            out = JsonValue::make_null();
            return true;
        }
        if (c == '-' || (c >= '0' && c <= '9')) return parse_integer(out);
        return fail("unexpected character");
    }

    bool parse_object(size_t depth, JsonValue& out) {
        ++pos_;  // '{'
        out = JsonValue::make_object();
        skip_ws();
        if (consume('}')) return true;
        int keys = 0;
        while (true) {
            skip_ws();
            if (pos_ >= text_.size() || text_[pos_] != '"') return fail("expected object key");
            std::string key;
            if (!parse_string(key, 128)) return false;
            if (out.find(key) != nullptr) return fail("duplicate object key");
            if (++keys > kMaxObjectKeys) return fail("too many object keys");
            skip_ws();
            if (!consume(':')) return fail("expected ':'");
            skip_ws();
            JsonValue value;
            if (!parse_value(depth + 1, value)) return false;
            out.set(key, std::move(value));
            skip_ws();
            if (consume(',')) continue;
            if (consume('}')) return true;
            return fail("expected ',' or '}'");
        }
    }

    bool parse_array(size_t depth, JsonValue& out) {
        ++pos_;  // '['
        out = JsonValue::make_array();
        skip_ws();
        if (consume(']')) return true;
        int items = 0;
        while (true) {
            if (++items > kMaxArrayItems) return fail("too many array items");
            skip_ws();
            JsonValue value;
            if (!parse_value(depth + 1, value)) return false;
            out.push(std::move(value));
            skip_ws();
            if (consume(',')) continue;
            if (consume(']')) return true;
            return fail("expected ',' or ']'");
        }
    }

    static bool append_utf8(std::string& out, uint32_t cp) {
        if (cp <= 0x7f) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7ff) {
            out.push_back(static_cast<char>(0xc0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        } else if (cp <= 0xffff) {
            out.push_back(static_cast<char>(0xe0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3f)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        } else if (cp <= 0x10ffff) {
            out.push_back(static_cast<char>(0xf0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3f)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3f)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        } else {
            return false;
        }
        return true;
    }

    bool parse_hex4(uint32_t& value) {
        if (pos_ + 4 > text_.size()) return fail("truncated unicode escape");
        value = 0;
        for (int i = 0; i < 4; ++i) {
            const char c = text_[pos_++];
            uint32_t digit = 0;
            if (c >= '0' && c <= '9') digit = static_cast<uint32_t>(c - '0');
            else if (c >= 'a' && c <= 'f') digit = static_cast<uint32_t>(c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') digit = static_cast<uint32_t>(c - 'A' + 10);
            else return fail("invalid unicode escape");
            value = (value << 4) | digit;
        }
        return true;
    }

    bool parse_string(std::string& out, size_t max_len = 0) {
        const size_t limit = max_len > 0 ? max_len : max_string_;
        if (!consume('"')) return fail("expected string");
        out.clear();
        while (pos_ < text_.size()) {
            const unsigned char c = static_cast<unsigned char>(text_[pos_++]);
            if (c == '"') return true;
            if (c < 0x20) return fail("control character in string");
            if (c == '\\') {
                if (pos_ >= text_.size()) return fail("truncated escape");
                const char e = text_[pos_++];
                char decoded = 0;
                switch (e) {
                    case '"': decoded = '"'; break;
                    case '\\': decoded = '\\'; break;
                    case '/': decoded = '/'; break;
                    case 'b': decoded = '\b'; break;
                    case 'f': decoded = '\f'; break;
                    case 'n': decoded = '\n'; break;
                    case 'r': decoded = '\r'; break;
                    case 't': decoded = '\t'; break;
                    case 'u': {
                        uint32_t cp = 0;
                        if (!parse_hex4(cp)) return false;
                        if (cp >= 0xd800 && cp <= 0xdbff) {
                            if (pos_ + 2 > text_.size() || text_[pos_] != '\\' || text_[pos_ + 1] != 'u') {
                                return fail("unpaired surrogate");
                            }
                            pos_ += 2;
                            uint32_t low = 0;
                            if (!parse_hex4(low)) return false;
                            if (low < 0xdc00 || low > 0xdfff) return fail("invalid surrogate pair");
                            cp = 0x10000 + ((cp - 0xd800) << 10) + (low - 0xdc00);
                        } else if (cp >= 0xdc00 && cp <= 0xdfff) {
                            return fail("unpaired surrogate");
                        }
                        if (!append_utf8(out, cp)) return fail("invalid code point");
                        if (out.size() > limit) return fail("string too long");
                        continue;
                    }
                    default: return fail("unknown escape");
                }
                out.push_back(decoded);
            } else {
                out.push_back(static_cast<char>(c));
            }
            if (out.size() > limit) return fail("string too long");
        }
        return fail("unterminated string");
    }

    bool parse_integer(JsonValue& out) {
        const size_t start = pos_;
        bool negative = false;
        if (text_[pos_] == '-') {
            negative = true;
            ++pos_;
            if (pos_ >= text_.size()) return fail("invalid number");
        }
        if (pos_ >= text_.size() || !std::isdigit(static_cast<unsigned char>(text_[pos_]))) {
            return fail("invalid number");
        }
        if (text_[pos_] == '0') {
            ++pos_;
            if (pos_ < text_.size() && std::isdigit(static_cast<unsigned char>(text_[pos_]))) {
                return fail("leading zero in number");
            }
        } else {
            while (pos_ < text_.size() && std::isdigit(static_cast<unsigned char>(text_[pos_]))) ++pos_;
        }
        if (pos_ < text_.size()) {
            const char c = text_[pos_];
            if (c == '.' || c == 'e' || c == 'E') return fail("fractional numbers are not supported");
        }
        const uint64_t limit = negative
            ? (static_cast<uint64_t>(std::numeric_limits<int64_t>::max()) + 1ULL)
            : static_cast<uint64_t>(std::numeric_limits<int64_t>::max());
        uint64_t magnitude = 0;
        for (size_t i = start + (negative ? 1 : 0); i < pos_; ++i) {
            const uint64_t digit = static_cast<uint64_t>(text_[i] - '0');
            if (magnitude > (limit - digit) / 10ULL) return fail("integer overflow");
            magnitude = magnitude * 10ULL + digit;
        }
        int64_t value = 0;
        if (negative) {
            if (magnitude == limit) {
                value = std::numeric_limits<int64_t>::min();
            } else {
                value = -static_cast<int64_t>(magnitude);
            }
        } else {
            value = static_cast<int64_t>(magnitude);
        }
        out = JsonValue::make_int(value);
        return true;
    }

    const std::string& text_;
    size_t max_depth_;
    size_t max_string_;
    size_t pos_ = 0;
    std::string error_;
};

void escape_into(const std::string& input, std::string& out) {
    out.push_back('"');
    for (unsigned char c : input) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20 || c >= 0x7f) {
                    static const char* hex = "0123456789abcdef";
                    out += "\\u00";
                    out.push_back(hex[(c >> 4) & 0xf]);
                    out.push_back(hex[c & 0xf]);
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    out.push_back('"');
}

void serialize_into(const JsonValue& value, std::string& out) {
    switch (value.type) {
        case JsonValue::Type::Null: out += "null"; break;
        case JsonValue::Type::Bool: out += value.bool_value ? "true" : "false"; break;
        case JsonValue::Type::Int: out += std::to_string(value.int_value); break;
        case JsonValue::Type::String: escape_into(value.string_value, out); break;
        case JsonValue::Type::Array: {
            out.push_back('[');
            for (size_t i = 0; i < value.array_value.size(); ++i) {
                if (i > 0) out.push_back(',');
                serialize_into(value.array_value[i], out);
            }
            out.push_back(']');
            break;
        }
        case JsonValue::Type::Object: {
            out.push_back('{');
            for (size_t i = 0; i < value.object_value.size(); ++i) {
                if (i > 0) out.push_back(',');
                escape_into(value.object_value[i].first, out);
                out.push_back(':');
                serialize_into(value.object_value[i].second, out);
            }
            out.push_back('}');
            break;
        }
    }
}

}  // namespace

JsonParseResult parse_json(const std::string& text, size_t max_depth, size_t max_string) {
    Parser parser(text, max_depth, max_string);
    return parser.run();
}

std::string serialize_json(const JsonValue& value) {
    std::string out;
    out.reserve(128);
    serialize_into(value, out);
    return out;
}

}  // namespace focus_worker
