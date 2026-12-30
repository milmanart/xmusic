// Minimal bounded JSON reader/writer for the Focus worker protocol.
//
// The worker deliberately does not depend on a third-party JSON library: the protocol is small,
// strict and bounded, and malformed input must never allocate unbounded memory or recurse deeply.
#pragma once

#include <cstdint>
#include <string>
#include <utility>
#include <vector>

namespace focus_worker {

struct JsonValue {
    enum class Type { Null, Bool, Int, String, Array, Object };

    Type type = Type::Null;
    bool bool_value = false;
    int64_t int_value = 0;
    std::string string_value;
    std::vector<JsonValue> array_value;
    std::vector<std::pair<std::string, JsonValue>> object_value;

    static JsonValue make_null();
    static JsonValue make_bool(bool value);
    static JsonValue make_int(int64_t value);
    static JsonValue make_string(std::string value);
    static JsonValue make_array();
    static JsonValue make_object();

    bool is_null() const { return type == Type::Null; }
    bool is_bool() const { return type == Type::Bool; }
    bool is_int() const { return type == Type::Int; }
    bool is_string() const { return type == Type::String; }
    bool is_array() const { return type == Type::Array; }
    bool is_object() const { return type == Type::Object; }

    const JsonValue* find(const std::string& key) const;
    JsonValue* find_mutable(const std::string& key);
    void set(const std::string& key, JsonValue value);
    void push(JsonValue value);
};

struct JsonParseResult {
    bool ok = false;
    JsonValue value;
    std::string error;
};

// Parses one JSON value. Rejects trailing bytes, duplicate object keys, control characters in
// strings, non-integer numbers and strings deeper/larger than the configured bounds.
JsonParseResult parse_json(const std::string& text, size_t max_depth = 16, size_t max_string = 1024);

// Encodes [value] as compact JSON. All strings are emitted ASCII-safe with standard escapes.
std::string serialize_json(const JsonValue& value);

}  // namespace focus_worker
