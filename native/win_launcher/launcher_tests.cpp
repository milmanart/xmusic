// Portable tests for the xMusic Windows launcher core.
//
// Builds and runs on Linux (g++) and Windows (MSVC/CMake) without creating real processes: a fake in-memory
// filesystem and fake process runner are injected into runLauncher(). One integration test uses StdFileSystem
// with a temporary directory to exercise the real atomic-replace/read/list paths.

#include "launcher_core.h"
#include "sha256.h"

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <map>
#include <string>
#include <system_error>
#include <vector>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

namespace fs = std::filesystem;
using namespace xmusic::launcher;

namespace {

int g_failures = 0;
int g_checks = 0;

void check(bool condition, const std::string& message, int line) {
    ++g_checks;
    if (!condition) {
        ++g_failures;
        std::cerr << "FAIL line " << line << ": " << message << "\n";
    }
}

#define CHECK(cond) check((cond), #cond, __LINE__)
#define CHECK_EQ(actual, expected)                                                              \
    do {                                                                                        \
        const auto& a_ = (actual);                                                              \
        const auto& e_ = (expected);                                                            \
        check(a_ == e_, std::string(#actual) + " == " + #expected, __LINE__);                   \
    } while (0)

#define CHECK_STR(actual, expected)                                                             \
    do {                                                                                        \
        const std::string a_ = (actual);                                                        \
        const std::string e_ = (expected);                                                      \
        if (!(a_ == e_)) {                                                                      \
            check(false, std::string(#actual) + " == " + #expected + " (got '" + a_ +           \
                            "', expected '" + e_ + "')",                                        \
                  __LINE__);                                                                    \
        } else {                                                                                \
            ++g_checks;                                                                         \
        }                                                                                       \
    } while (0)

fs::path uniqueTestDir(const std::string& name) {
    const auto tick = std::chrono::duration_cast<std::chrono::nanoseconds>(
                          std::chrono::high_resolution_clock::now().time_since_epoch())
                          .count();
    static int counter = 0;
    fs::path base = fs::temp_directory_path() / ("xmusic-" + name + "-" + std::to_string(tick) + "-" +
                                                 std::to_string(++counter));
    std::error_code ec;
    fs::create_directories(base, ec);
    return base;
}

struct ScopedDir {
    fs::path path;
    explicit ScopedDir(fs::path p) : path(std::move(p)) {}
    ~ScopedDir() {
        std::error_code ec;
        fs::remove_all(path, ec);
    }
};

// ---------------------------------------------------------------------------------------------------------
// Fakes
// ---------------------------------------------------------------------------------------------------------

struct FakeNode {
    bool isDir = false;
    bool isLink = false;
    int64_t mtime = 0;
    std::string data;
};

class FakeFileSystem final : public FileSystem {
public:
    std::map<std::string, FakeNode> nodes;
    int writeCount = 0;
    int replaceCount = 0;
    bool failWrite = false;
    bool failReplace = false;
    bool lockHeld = false;
    bool failLock = false;
    std::string errorOnReadSubstring;

    static std::string key(const fs::path& p) { return p.lexically_normal().generic_u8string(); }

    void addDir(const fs::path& p, int64_t mtime = 0, bool isLink = false) {
        nodes[key(p)] = FakeNode{true, isLink, mtime, ""};
    }
    void addFile(const fs::path& p, const std::string& data, int64_t mtime = 0, bool isLink = false) {
        nodes[key(p)] = FakeNode{false, isLink, mtime, data};
    }
    bool has(const fs::path& p) const { return nodes.find(key(p)) != nodes.end(); }
    bool isLink(const fs::path& p) const {
        auto it = nodes.find(key(p));
        return it != nodes.end() && it->second.isLink;
    }
    std::string text(const fs::path& p) const {
        auto it = nodes.find(key(p));
        return it == nodes.end() ? std::string() : it->second.data;
    }
    void erase(const fs::path& p) { nodes.erase(key(p)); }

    bool isDirectory(const fs::path& path) override {
        auto it = nodes.find(key(path));
        return it != nodes.end() && it->second.isDir && !it->second.isLink;
    }
    bool isRegularFile(const fs::path& path) override {
        auto it = nodes.find(key(path));
        return it != nodes.end() && !it->second.isDir && !it->second.isLink;
    }
    ReadStatus readFileCapped(const fs::path& path, size_t maxBytes, std::string& out,
                              std::string& error) override {
        out.clear();
        error.clear();
        const std::string k = key(path);
        if (!errorOnReadSubstring.empty() && k.find(errorOnReadSubstring) != std::string::npos) {
            error = "injected read error";
            return ReadStatus::Error;
        }
        auto it = nodes.find(k);
        if (it == nodes.end()) return ReadStatus::NotFound;
        if (it->second.isDir || it->second.isLink) {
            error = "not a plain file";
            return ReadStatus::Error;
        }
        if (it->second.data.size() > maxBytes) return ReadStatus::TooLarge;
        out = it->second.data;
        return ReadStatus::Ok;
    }
    bool hashFileSha256(const fs::path& path, uint64_t maxBytes, std::string& outHex, uint64_t& outSize,
                        std::string& error) override {
        outHex.clear();
        outSize = 0;
        error.clear();
        auto it = nodes.find(key(path));
        if (it == nodes.end() || it->second.isDir || it->second.isLink) {
            error = "not a plain regular file";
            return false;
        }
        if (it->second.data.size() > maxBytes) {
            error = "file exceeds size limit";
            return false;
        }
        outSize = it->second.data.size();
        outHex = xmusic::sha256Hex(it->second.data);
        return true;
    }
    bool writeFile(const fs::path& path, const std::string& data, std::string& error) override {
        error.clear();
        ++writeCount;
        if (failWrite) {
            error = "injected write failure";
            return false;
        }
        nodes[key(path)] = FakeNode{false, false, 0, data};
        return true;
    }
    bool writeFileExclusive(const fs::path& path, const std::string& data, std::string& error) override {
        error.clear();
        ++writeCount;
        if (failWrite) {
            error = "injected write failure";
            return false;
        }
        if (has(path)) {
            error = "destination exists";
            return false;
        }
        nodes[key(path)] = FakeNode{false, false, 0, data};
        return true;
    }
    bool acquireInstallLock(const fs::path& root, std::string& error) override {
        error.clear();
        (void)root;
        if (failLock || lockHeld) {
            error = "injected lock failure";
            return false;
        }
        lockHeld = true;
        auto it = nodes.find(key(root));
        if (it == nodes.end() || !it->second.isDir) {
            error = "root missing";
            lockHeld = false;
            return false;
        }
        return true;
    }
    void releaseInstallLock(const fs::path& root) override {
        (void)root;
        lockHeld = false;
    }
    bool atomicReplace(const fs::path& tmpPath, const fs::path& dstPath, std::string& error) override {
        error.clear();
        ++replaceCount;
        if (failReplace) {
            error = "injected replace failure";
            return false;
        }
        auto tmp = nodes.find(key(tmpPath));
        if (tmp == nodes.end() || tmp->second.isDir || tmp->second.isLink) {
            error = "temporary file missing or link";
            return false;
        }
        auto dst = nodes.find(key(dstPath));
        if (dst != nodes.end() && dst->second.isLink) {
            error = "refusing to replace link/reparse destination";
            return false;
        }
        FakeNode copy = tmp->second;
        nodes.erase(tmp);
        nodes[key(dstPath)] = copy;
        return true;
    }
    bool removeFile(const fs::path& path, std::string& error) override {
        error.clear();
        nodes.erase(key(path));
        return true;
    }
    bool listDirectory(const fs::path& path, std::vector<DirEntry>& out, std::string& error) override {
        out.clear();
        error.clear();
        auto dir = nodes.find(key(path));
        if (dir == nodes.end() || !dir->second.isDir || dir->second.isLink) {
            error = "not a directory";
            return false;
        }
        const std::string dirKey = key(path);
        for (const auto& [nodeKey, node] : nodes) {
            if (nodeKey == dirKey) continue;
            fs::path nodePath(nodeKey);
            if (key(nodePath.parent_path()) != dirKey) continue;
            DirEntry entry;
            entry.name = nodePath.filename().generic_string();
            entry.isDirectory = node.isDir && !node.isLink;
            entry.isLink = node.isLink;
            entry.mtimeSeconds = node.mtime;
            out.push_back(entry);
        }
        return true;
    }
    bool removeTree(const fs::path& path, std::string& error) override {
        error.clear();
        const std::string dirKey = key(path);
        auto root = nodes.find(dirKey);
        if (root == nodes.end()) return true;
        if (root->second.isLink || !root->second.isDir) {
            error = "not a plain directory";
            return false;
        }
        const std::string prefix = dirKey + "/";
        for (const auto& [nodeKey, node] : nodes) {
            if (nodeKey == dirKey) continue;
            if (nodeKey.rfind(prefix, 0) == 0 && node.isLink) {
                error = "refusing to remove tree containing link";
                return false;
            }
        }
        for (auto it = nodes.begin(); it != nodes.end();) {
            if (it->first == dirKey || it->first.rfind(prefix, 0) == 0) {
                it = nodes.erase(it);
            } else {
                ++it;
            }
        }
        return true;
    }
};

class FakeRunner final : public ProcessRunner {
public:
    std::vector<ProcessSpec> specs;
    int exitCode = 0;
    bool fail = false;
    std::string failure = "injected launch failure";

    LaunchOutcome run(const ProcessSpec& spec) override {
        specs.push_back(spec);
        if (fail) return LaunchOutcome{false, -1, failure};
        return LaunchOutcome{true, exitCode, ""};
    }
};

const fs::path kRoot("/install");

void makeRuntime(FakeFileSystem& f, const fs::path& root = kRoot) {
    f.addDir(root);
    f.addDir(root / "versions");
    f.addDir(root / "runtime");
    f.addDir(root / "runtime" / "bin");
    f.addFile(root / "runtime" / "bin" / "javaw.exe", "MZ");
    f.addFile(root / INSTALL_MARKER_NAME, INSTALL_MARKER_CONTENT);
}

void addVersion(FakeFileSystem& f, const std::string& version, int64_t mtime = 0,
                const std::string& args = "-cp\nlib\nwin.milmanart.xmusic.desktop.MainKt\n",
                const fs::path& root = kRoot) {
    f.addDir(root / "versions" / version, mtime);
    f.addDir(root / "versions" / version / "app", mtime);
    f.addDir(root / "versions" / version / "app" / "lib", mtime);
    f.addFile(root / "versions" / version / "app" / "lib" / "a.jar", "jar-" + version, mtime);
    if (args.find("-Dxmusic.xcore.dir=.") != std::string::npos) {
        f.addFile(root / "versions" / version / "app" / "xcore.dll", "xcore", mtime);
    }
    if (args.find("-Dxmusic.smtc.dir=.") != std::string::npos) {
        f.addFile(root / "versions" / version / "app" / "win_smtc.dll", "smtc", mtime);
    }
    f.addFile(root / "versions" / version / "app" / "jvmArgs.txt", args, mtime);
}

void writeCurrent(FakeFileSystem& f, const CurrentState& state, const fs::path& root = kRoot) {
    f.addFile(root / "current.json", serializeCurrentJson(state));
}

CurrentState readCurrent(const FakeFileSystem& f, const fs::path& root = kRoot) {
    CurrentState state;
    std::string error;
    CHECK(parseCurrentJson(f.text(root / "current.json"), state, error));
    return state;
}

std::string argFilePath(const std::string& version, const fs::path& root = kRoot) {
    return "@" + (root / "versions" / version / "app" / "jvmArgs.txt").u8string();
}

// ---------------------------------------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------------------------------------

void testParserAndSerializer() {
    CurrentState s;
    std::string err;
    CHECK(parseCurrentJson(
        "\xEF\xBB\xBF  {\"version\":\"1.2.3\",\"previous\":\"1.2.2\",\"pending\":true,\"tries\":2,"
        "\"started_at\":1000,\"rolledBackFrom\":\"\",\"extra\":{\"a\":[1,2,true,null]},\"u\":\"x\\u00e9\"}  \n",
        s, err));
    CHECK_STR(s.version, "1.2.3");
    CHECK_STR(s.previous, "1.2.2");
    CHECK(s.pending);
    CHECK_EQ(s.tries, 2);
    CHECK_EQ(s.startedAt, 1000);
    CHECK_STR(s.rolledBackFrom, "");

    CHECK(parseCurrentJson("{\"version\":\"1.2.3\"}", s, err));
    CHECK_STR(s.version, "1.2.3");
    CHECK_STR(s.previous, "");
    CHECK(!s.pending);
    CHECK_EQ(s.tries, 0);
    CHECK_EQ(s.startedAt, 0);

    CHECK(parseCurrentJson(
        "{\"previous\":null,\"rolledBackFrom\":null,\"version\":\"1.0.0\",\"started_at\":1000.75,"
        "\"pending\":false,\"tries\":0.0}",
        s, err));
    CHECK_STR(s.previous, "");
    CHECK_STR(s.rolledBackFrom, "");
    CHECK_EQ(s.startedAt, 1000);
    CHECK(!s.pending);

    CHECK(parseCurrentJson("{\"version\":\"1.0.0\",\"tries\":1.0,\"started_at\":1e3}", s, err));
    CHECK_EQ(s.tries, 1);
    CHECK_EQ(s.startedAt, 1000);

    // Serializer round-trip and deterministic all-fields output.
    CurrentState in;
    in.version = "2.0.0";
    in.previous = "1.0.0";
    in.pending = true;
    in.tries = 3;
    in.startedAt = 1700000000;
    in.rolledBackFrom = "0.9.0";
    const std::string json = serializeCurrentJson(in);
    CHECK_STR(json,
              "{\"version\":\"2.0.0\",\"previous\":\"1.0.0\",\"pending\":true,\"tries\":3,"
              "\"started_at\":1700000000,\"rolledBackFrom\":\"0.9.0\"}\n");
    CurrentState out;
    CHECK(parseCurrentJson(json, out, err));
    CHECK_STR(out.version, "2.0.0");
    CHECK_STR(out.previous, "1.0.0");
    CHECK(out.pending);
    CHECK_EQ(out.tries, 3);
    CHECK_EQ(out.startedAt, 1700000000);
    CHECK_STR(out.rolledBackFrom, "0.9.0");

    // Rejections.
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\"} trailing", s, err));
    CHECK(!parseCurrentJson("[]", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\"", s, err));
    CHECK(!parseCurrentJson("{\"version\":1}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",\"pending\":\"yes\"}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",\"pending\":1}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",\"tries\":-1}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",\"tries\":1.5}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",\"tries\":1001}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",\"started_at\":-5}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",\"started_at\":\"soon\"}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"a\nb\"}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"\\uD800\"}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",\"unknown\":[1,}", s, err));
    CHECK(!parseCurrentJson("{\"version\":\"1.0.0\",\"deep\":" + std::string(40, '[') + std::string(40, ']') + "}",
                            s, err));
    std::string huge = "{\"version\":\"1.0.0\",\"pad\":\"" + std::string(MAX_CURRENT_JSON_BYTES, 'x') + "\"}";
    CHECK(!parseCurrentJson(huge, s, err));
}

void testSafeVersionNames() {
    CHECK(isSafeVersionName("1.0.0"));
    CHECK(isSafeVersionName("0.3.53"));
    CHECK(isSafeVersionName("1.0.0-beta.1"));
    CHECK(isSafeVersionName("v1_2+meta"));
    CHECK(isSafeVersionName("a"));
    CHECK(!isSafeVersionName(""));
    CHECK(!isSafeVersionName("."));
    CHECK(!isSafeVersionName(".."));
    CHECK(!isSafeVersionName(".hidden"));
    CHECK(!isSafeVersionName("../evil"));
    CHECK(!isSafeVersionName("1/2"));
    CHECK(!isSafeVersionName("1\\2"));
    CHECK(!isSafeVersionName("C:\\x"));
    CHECK(!isSafeVersionName("/abs"));
    CHECK(!isSafeVersionName("1.0.0."));
    CHECK(!isSafeVersionName("2.0.0.tmp"));
    CHECK(!isSafeVersionName("2.0.0.TMP"));
    CHECK(!isSafeVersionName("-1.0.0"));
    CHECK(!isSafeVersionName("1.0.0 "));
    CHECK(!isSafeVersionName("a b"));
    CHECK(!isSafeVersionName("1.0.0\n"));
    CHECK(!isSafeVersionName("CON"));
    CHECK(!isSafeVersionName("nul.txt"));
    CHECK(!isSafeVersionName("COM1"));
    CHECK(!isSafeVersionName("lpt9.1"));
    CHECK(!isSafeVersionName(std::string(97, '1')));
    CHECK(isSafeVersionName(std::string(96, '1')));
}

void testPendingDecisionTable() {
    CurrentState s;
    s.version = "2.0.0";
    s.previous = "1.0.0";
    s.pending = false;
    PendingDecision d = decidePendingAttempt(s, true, 5000);
    CHECK(!d.rollback);
    CHECK(!d.stateChanged);
    CHECK_STR(d.next.version, "2.0.0");

    // First pending launch always counts as attempt 1 (even if the updater pre-set started_at near now).
    s.pending = true;
    s.tries = 0;
    s.startedAt = 1000;
    d = decidePendingAttempt(s, true, 1005);
    CHECK(!d.rollback);
    CHECK(d.stateChanged);
    CHECK_EQ(d.next.tries, 1);
    CHECK_EQ(d.next.startedAt, 1005);
    CHECK(d.next.pending);

    // Second launch within 120s: same attempt, nothing changes.
    s.tries = 1;
    s.startedAt = 1000;
    d = decidePendingAttempt(s, true, 1120);
    CHECK(!d.rollback);
    CHECK(!d.stateChanged);
    CHECK_EQ(d.next.tries, 1);
    CHECK_EQ(d.next.startedAt, 1000);

    // Clock moved backwards: still same attempt (no accidental burn).
    d = decidePendingAttempt(s, true, 900);
    CHECK(!d.stateChanged);
    CHECK_EQ(d.next.tries, 1);

    // 121s later: attempt 2.
    d = decidePendingAttempt(s, true, 1121);
    CHECK(d.stateChanged);
    CHECK_EQ(d.next.tries, 2);
    CHECK_EQ(d.next.startedAt, 1121);

    // Third separated attempt (tries becomes 3 > 2): rollback when previous is usable.
    s.tries = 2;
    s.startedAt = 1000;
    d = decidePendingAttempt(s, true, 1200);
    CHECK(d.rollback);
    CHECK(d.stateChanged);
    CHECK_STR(d.next.version, "1.0.0");
    CHECK_STR(d.next.previous, "");
    CHECK_STR(d.next.rolledBackFrom, "2.0.0");
    CHECK(!d.next.pending);
    CHECK_EQ(d.next.tries, 0);
    CHECK_EQ(d.next.startedAt, 1200);

    // Same threshold without a usable previous version: stay on the pending version, keep retrying later.
    s.tries = 2;
    s.startedAt = 1000;
    d = decidePendingAttempt(s, false, 1200);
    CHECK(!d.rollback);
    CHECK(d.rollbackUnavailable);
    CHECK_STR(d.next.version, "2.0.0");
    CHECK(d.next.pending);
    CHECK_EQ(d.next.tries, 3);
    CHECK_STR(d.next.rolledBackFrom, "");

    // Counter is capped when rollback keeps failing.
    s.tries = 3;
    s.startedAt = 1000;
    d = decidePendingAttempt(s, false, 1300);
    CHECK(d.rollbackUnavailable);
    CHECK_EQ(d.next.tries, 3);
    CHECK_EQ(d.next.startedAt, 1300);

    // Quick relaunch inside the gap after the threshold must not rewrite state or rollback immediately, even if
    // the previous version became available in the meantime.
    s.tries = 3;
    s.startedAt = 1000;
    d = decidePendingAttempt(s, true, 1060);
    CHECK(!d.rollback);
    CHECK(!d.rollbackUnavailable);
    CHECK(!d.stateChanged);
    CHECK_EQ(d.next.tries, 3);
    CHECK_EQ(d.next.startedAt, 1000);
    CHECK_STR(d.next.version, "2.0.0");
}

void testCorruptCurrentJsonRecovery() {
    FakeFileSystem f;
    FakeRunner runner;
    makeRuntime(f);
    addVersion(f, "1.0.0", 100);
    addVersion(f, "2.0.0", 200);
    // Incomplete version (newer) and a complete .tmp staging directory (newest) must both be ignored.
    f.addDir(kRoot / "versions" / "3.0.0", 999);
    f.addDir(kRoot / "versions" / "3.0.0" / "app", 999);
    addVersion(f, ".2.5.0.tmp", 1000);
    f.addFile(kRoot / "current.json", "{\"version\":\"2.0.0\", broken");

    LauncherDependencies deps{f, runner, 5000};
    LaunchResult r = runLauncher(kRoot, {}, deps);
    CHECK_EQ(r.exitCode, 0);
    CHECK(r.recovered);
    CHECK(!r.rolledBack);
    CHECK_STR(r.targetVersion, "2.0.0");
    CHECK_STR(r.error, "");
    CHECK_EQ(runner.specs.size(), size_t(1));
    if (runner.specs.size() == 1) {
        const ProcessSpec& spec = runner.specs[0];
        CHECK(spec.executable == (kRoot / "runtime" / "bin" / "javaw.exe"));
        CHECK(spec.workingDirectory == (kRoot / "versions" / "2.0.0" / "app"));
        CHECK_EQ(spec.args.size(), size_t(1));
        if (!spec.args.empty()) CHECK_STR(spec.args[0], argFilePath("2.0.0"));
    }
    CurrentState state = readCurrent(f);
    CHECK_STR(state.version, "2.0.0");
    CHECK_STR(state.previous, "1.0.0");
    CHECK(!state.pending);
    CHECK_EQ(state.tries, 0);
    CHECK_EQ(state.startedAt, 5000);
    CHECK_STR(state.rolledBackFrom, "");
    CHECK(!f.has(kRoot / "current.json.tmp"));
    CHECK_EQ(f.writeCount, 1);
    CHECK_EQ(f.replaceCount, 1);
}

void testRecoverySelectionRules() {
    // Newest complete directory by mtime wins, even if its version string sorts lower.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "9.0.0", 100);
        addVersion(f, "1.0.0", 200);
        LauncherDependencies deps{f, runner, 300};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
        CHECK_STR(readCurrent(f).previous, "9.0.0");
    }
    // Equal mtimes tie-break by numeric-aware version order (1.0.10 > 1.0.9), not lexicographically.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.9", 50);
        addVersion(f, "1.0.10", 50);
        LauncherDependencies deps{f, runner, 60};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.10");
        CHECK_STR(readCurrent(f).previous, "1.0.9");
    }
    // Missing current.json recovers too.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        LauncherDependencies deps{f, runner, 20};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, 0);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
        CHECK_STR(readCurrent(f).version, "1.0.0");
        CHECK_STR(readCurrent(f).previous, "");
    }
    // Oversized current.json is treated as corrupt and recovered.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        f.addFile(kRoot / "current.json", std::string(MAX_CURRENT_JSON_BYTES + 10, 'x'));
        LauncherDependencies deps{f, runner, 20};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
        CHECK_STR(readCurrent(f).version, "1.0.0");
    }
    // current.json that is a link/reparse point is rejected and never overwritten/replaced.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        CurrentState crafted;
        crafted.version = "2.0.0";
        f.addFile(kRoot / "current.json", serializeCurrentJson(crafted), 0, /*isLink=*/true);
        LauncherDependencies deps{f, runner, 20};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitStateWriteFailed);
        CHECK(runner.specs.empty());
        CHECK(f.isLink(kRoot / "current.json"));
    }
    // Unsafe current version ("../evil") never escapes to a complete tree outside versions/.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        // A complete looking tree outside the install root that path traversal would target.
        f.addDir("/evil", 500);
        f.addDir("/evil/app", 500);
        f.addFile("/evil/app/jvmArgs.txt", "-cp\n", 500);
        CurrentState crafted;
        crafted.version = "../evil";
        writeCurrent(f, crafted);
        LauncherDependencies deps{f, runner, 20};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
        CHECK_STR(readCurrent(f).version, "1.0.0");
        CHECK_EQ(runner.specs.size(), size_t(1));
        if (runner.specs.size() == 1) {
            CHECK_EQ(runner.specs[0].args[0], argFilePath("1.0.0"));
        }
    }
    // Absolute-path version name is rejected likewise.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        CurrentState crafted;
        crafted.version = "/evil";
        writeCurrent(f, crafted);
        LauncherDependencies deps{f, runner, 20};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
    }
}

void testTwoLaunchesWithinGapOneAttempt() {
    FakeFileSystem f;
    FakeRunner runner;
    makeRuntime(f);
    addVersion(f, "1.0.0", 10);
    CurrentState s;
    s.version = "1.0.0";
    s.pending = true;
    s.tries = 0;
    s.startedAt = 0;
    writeCurrent(f, s);

    LauncherDependencies d1{f, runner, 1000};
    LaunchResult r = runLauncher(kRoot, {}, d1);
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.rolledBack);
    CurrentState st = readCurrent(f);
    CHECK_EQ(st.tries, 1);
    CHECK_EQ(st.startedAt, 1000);
    CHECK(st.pending);
    CHECK_EQ(f.writeCount, 1);

    // Second launch 60s later: still the same attempt, no rewrite.
    LauncherDependencies d2{f, runner, 1060};
    r = runLauncher(kRoot, {}, d2);
    CHECK_EQ(r.exitCode, 0);
    st = readCurrent(f);
    CHECK_EQ(st.tries, 1);
    CHECK_EQ(st.startedAt, 1000);
    CHECK_EQ(f.writeCount, 1);
    CHECK_EQ(runner.specs.size(), size_t(2));

    // Exactly at the 120s boundary still counts as the same attempt.
    LauncherDependencies d3{f, runner, 1120};
    r = runLauncher(kRoot, {}, d3);
    CHECK_EQ(r.exitCode, 0);
    st = readCurrent(f);
    CHECK_EQ(st.tries, 1);
    CHECK_EQ(st.startedAt, 1000);
    CHECK_EQ(f.writeCount, 1);
    CHECK_EQ(runner.specs.size(), size_t(3));

    // 121s after the recorded start is a separated launch -> attempt 2.
    LauncherDependencies d4{f, runner, 1121};
    r = runLauncher(kRoot, {}, d4);
    CHECK_EQ(r.exitCode, 0);
    st = readCurrent(f);
    CHECK_EQ(st.tries, 2);
    CHECK_EQ(st.startedAt, 1121);
    CHECK_EQ(f.writeCount, 2);
    CHECK_EQ(runner.specs.size(), size_t(4));

    // Even if the updater pre-seeded started_at=now with tries=0, the first launch counts as attempt 1.
    s.pending = true;
    s.tries = 0;
    s.startedAt = 2000;
    writeCurrent(f, s);
    LauncherDependencies d5{f, runner, 2005};
    r = runLauncher(kRoot, {}, d5);
    CHECK_EQ(r.exitCode, 0);
    st = readCurrent(f);
    CHECK_EQ(st.tries, 1);
    CHECK_EQ(st.startedAt, 2005);
}

void testThirdSeparatedAttemptRollsBack() {
    FakeFileSystem f;
    FakeRunner runner;
    makeRuntime(f);
    addVersion(f, "1.0.0", 10);
    addVersion(f, "2.0.0", 20);
    CurrentState s;
    s.version = "2.0.0";
    s.previous = "1.0.0";
    s.pending = true;
    s.tries = 0;
    s.startedAt = 0;
    writeCurrent(f, s);

    auto launchAt = [&](int64_t now) {
        LauncherDependencies deps{f, runner, now};
        return runLauncher(kRoot, {}, deps);
    };

    LaunchResult r = launchAt(1000);  // attempt 1
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.rolledBack);
    CHECK_STR(r.targetVersion, "2.0.0");
    CHECK_EQ(readCurrent(f).tries, 1);
    CHECK_EQ(readCurrent(f).startedAt, 1000);

    r = launchAt(1010);  // same attempt (within 120s)
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.rolledBack);
    CHECK_STR(r.targetVersion, "2.0.0");
    CHECK_EQ(readCurrent(f).tries, 1);

    r = launchAt(1201);  // attempt 2 (201s after 1000)
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.rolledBack);
    CHECK_STR(r.targetVersion, "2.0.0");
    CHECK_EQ(readCurrent(f).tries, 2);
    CHECK_EQ(readCurrent(f).startedAt, 1201);

    r = launchAt(1300);  // same attempt as 1201 (99s)
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.rolledBack);
    CHECK_STR(r.targetVersion, "2.0.0");
    CHECK_EQ(readCurrent(f).tries, 2);

    r = launchAt(1400);  // attempt 3 (199s after 1201) -> tries=3 > 2 -> rollback
    CHECK_EQ(r.exitCode, 0);
    CHECK(r.rolledBack);
    CHECK_STR(r.targetVersion, "1.0.0");
    CurrentState rolled = readCurrent(f);
    CHECK_STR(rolled.version, "1.0.0");
    CHECK_STR(rolled.previous, "");
    CHECK(!rolled.pending);
    CHECK_EQ(rolled.tries, 0);
    CHECK_EQ(rolled.startedAt, 1400);
    CHECK_STR(rolled.rolledBackFrom, "2.0.0");
    CHECK_EQ(runner.specs.size(), size_t(5));
    if (runner.specs.size() == 5) {
        const ProcessSpec& spec = runner.specs.back();
        CHECK(spec.workingDirectory == (kRoot / "versions" / "1.0.0" / "app"));
        CHECK_EQ(spec.args.size(), size_t(1));
        if (!spec.args.empty()) CHECK_STR(spec.args[0], argFilePath("1.0.0"));
    }

    const int writesAfterRollback = f.writeCount;
    r = launchAt(1500);  // steady state: launches 1.0.0 without rewriting current.json
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.rolledBack);
    CHECK_STR(r.targetVersion, "1.0.0");
    CHECK_EQ(f.writeCount, writesAfterRollback);
    CHECK_EQ(runner.specs.size(), size_t(6));
}

void testRollbackUnavailableKeepsPendingVersion() {
    FakeFileSystem f;
    FakeRunner runner;
    makeRuntime(f);
    addVersion(f, "2.0.0", 20);
    CurrentState s;
    s.version = "2.0.0";
    s.previous = "1.0.0";  // missing/incomplete previous version
    s.pending = true;
    s.tries = 2;
    s.startedAt = 0;
    writeCurrent(f, s);

    LauncherDependencies deps{f, runner, 500};
    LaunchResult r = runLauncher(kRoot, {}, deps);
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.rolledBack);
    CHECK_STR(r.targetVersion, "2.0.0");
    CurrentState st = readCurrent(f);
    CHECK_STR(st.version, "2.0.0");
    CHECK(st.pending);
    CHECK_EQ(st.tries, 3);
    CHECK_EQ(st.startedAt, 500);
    CHECK_STR(st.rolledBackFrom, "");

    // Same attempt within 120s does not increment further.
    LauncherDependencies deps2{f, runner, 510};
    r = runLauncher(kRoot, {}, deps2);
    CHECK_EQ(r.exitCode, 0);
    CHECK_EQ(readCurrent(f).tries, 3);

    // Another separated attempt retries rollback and caps the stored counter at 3.
    LauncherDependencies deps3{f, runner, 700};
    r = runLauncher(kRoot, {}, deps3);
    CHECK_EQ(r.exitCode, 0);
    CHECK_STR(r.targetVersion, "2.0.0");
    st = readCurrent(f);
    CHECK_EQ(st.tries, 3);
    CHECK_EQ(st.startedAt, 700);

    // Once previous becomes complete, the next separated launch rolls back.
    addVersion(f, "1.0.0", 10);
    LauncherDependencies deps4{f, runner, 900};
    r = runLauncher(kRoot, {}, deps4);
    CHECK_EQ(r.exitCode, 0);
    CHECK(r.rolledBack);
    CHECK_STR(r.targetVersion, "1.0.0");
    st = readCurrent(f);
    CHECK_STR(st.version, "1.0.0");
    CHECK_STR(st.rolledBackFrom, "2.0.0");
    CHECK(!st.pending);
    CHECK_EQ(st.tries, 0);

    // previous == version is never treated as a rollback target.
    FakeFileSystem f2;
    FakeRunner runner2;
    makeRuntime(f2);
    addVersion(f2, "2.0.0", 20);
    CurrentState self;
    self.version = "2.0.0";
    self.previous = "2.0.0";
    self.pending = true;
    self.tries = 2;
    self.startedAt = 0;
    writeCurrent(f2, self);
    LauncherDependencies deps5{f2, runner2, 1000};
    r = runLauncher(kRoot, {}, deps5);
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.rolledBack);
    CHECK_STR(r.targetVersion, "2.0.0");
    CHECK_EQ(readCurrent(f2).tries, 3);
    CHECK_STR(readCurrent(f2).version, "2.0.0");

    // Unsafe previous path ("../evil") is never used for rollback.
    FakeFileSystem f3;
    FakeRunner runner3;
    makeRuntime(f3);
    addVersion(f3, "2.0.0", 20);
    f3.addDir("/evil", 100);
    f3.addDir("/evil/app", 100);
    f3.addFile("/evil/app/jvmArgs.txt", "-cp\n", 100);
    CurrentState traversal;
    traversal.version = "2.0.0";
    traversal.previous = "../evil";
    traversal.pending = true;
    traversal.tries = 2;
    traversal.startedAt = 0;
    writeCurrent(f3, traversal);
    LauncherDependencies deps6{f3, runner3, 2000};
    r = runLauncher(kRoot, {}, deps6);
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.rolledBack);
    CHECK_STR(r.targetVersion, "2.0.0");
    CHECK_STR(readCurrent(f3).version, "2.0.0");
    CHECK_EQ(runner3.specs.size(), size_t(1));
    if (runner3.specs.size() == 1) {
        CHECK_EQ(runner3.specs[0].args[0], argFilePath("2.0.0"));
    }
}

void testAtomicWriteFailureLeavesPreviousIntact() {
    // Pending bookkeeping write fails at atomic replace: old current.json stays byte-identical, no launch.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        const std::string original = "{\"version\":\"1.0.0\",\"previous\":\"\",\"pending\":true,\"tries\":0,"
                                     "\"started_at\":0,\"rolledBackFrom\":\"\"}\n";
        f.addFile(kRoot / "current.json", original);
        f.failReplace = true;
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitStateWriteFailed);
        CHECK(!r.error.empty());
        CHECK(!r.rolledBack);
        CHECK(runner.specs.empty());
        CHECK_STR(f.text(kRoot / "current.json"), original);
        CHECK(!f.has(kRoot / "current.json.tmp"));
        CHECK_EQ(f.replaceCount, 1);
    }
    // Write failure before replace behaves the same.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        const std::string original = "{\"version\":\"1.0.0\",\"pending\":true,\"tries\":0,\"started_at\":0}\n";
        f.addFile(kRoot / "current.json", original);
        f.failWrite = true;
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitStateWriteFailed);
        CHECK(runner.specs.empty());
        CHECK_STR(f.text(kRoot / "current.json"), original);
        CHECK(!f.has(kRoot / "current.json.tmp"));
    }
    // Recovery write failure: corrupt current.json stays intact and nothing is launched.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        f.addFile(kRoot / "current.json", "not json at all");
        f.failReplace = true;
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitStateWriteFailed);
        CHECK(runner.specs.empty());
        CHECK_STR(f.text(kRoot / "current.json"), "not json at all");
        CHECK(!f.has(kRoot / "current.json.tmp"));
    }
    // Rollback write failure: previous state (pending current version) stays intact, no launch.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        addVersion(f, "2.0.0", 20);
        CurrentState s;
        s.version = "2.0.0";
        s.previous = "1.0.0";
        s.pending = true;
        s.tries = 2;
        s.startedAt = 0;
        const std::string original = serializeCurrentJson(s);
        writeCurrent(f, s);
        f.failReplace = true;
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitStateWriteFailed);
        CHECK(runner.specs.empty());
        CHECK_STR(f.text(kRoot / "current.json"), original);
    }
    // State read error is reported without overwriting or launching.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        const std::string original = "{\"version\":\"1.0.0\"}\n";
        f.addFile(kRoot / "current.json", original);
        f.errorOnReadSubstring = "current.json";
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitStateWriteFailed);
        CHECK(runner.specs.empty());
        CHECK_STR(f.text(kRoot / "current.json"), original);
    }
}

void testArgumentPassthroughAndExitCode() {
    FakeFileSystem f;
    FakeRunner runner;
    makeRuntime(f);
    addVersion(f, "1.0.0", 10);
    CurrentState s;
    s.version = "1.0.0";
    writeCurrent(f, s);
    runner.exitCode = 7;

    const std::vector<std::string> args = {"--after-update", "--smoke-exit-ms=3000", "two words", ""};
    LauncherDependencies deps{f, runner, 1000};
    LaunchResult r = runLauncher(kRoot, args, deps);
    CHECK_EQ(r.exitCode, 7);
    CHECK(!r.rolledBack);
    CHECK(!r.recovered);
    CHECK_STR(r.error, "");
    CHECK_STR(r.targetVersion, "1.0.0");
    CHECK_EQ(runner.specs.size(), size_t(1));
    if (runner.specs.size() == 1) {
        const ProcessSpec& spec = runner.specs[0];
        CHECK(spec.executable == (kRoot / "runtime" / "bin" / "javaw.exe"));
        CHECK(spec.workingDirectory == (kRoot / "versions" / "1.0.0" / "app"));
        CHECK_EQ(spec.args.size(), size_t(5));
        if (spec.args.size() == 5) {
            CHECK_STR(spec.args[0], argFilePath("1.0.0"));
            CHECK_STR(spec.args[1], "--after-update");
            CHECK_STR(spec.args[2], "--smoke-exit-ms=3000");
            CHECK_STR(spec.args[3], "two words");
            CHECK_STR(spec.args[4], "");
        }
    }
    // A non-pending launch never rewrites current.json.
    CHECK_EQ(f.writeCount, 0);
    CHECK_EQ(f.replaceCount, 0);

    // Process creation failure returns the launcher's process error code.
    runner.fail = true;
    runner.exitCode = 0;
    LaunchResult r2 = runLauncher(kRoot, args, deps);
    CHECK_EQ(r2.exitCode, kExitProcessFailed);
    CHECK(!r2.error.empty());
    CHECK_EQ(runner.specs.size(), size_t(2));
}

void testMissingLayoutAndIncompleteVersions() {
    // Missing runtime: reject before touching state or launching.
    {
        FakeFileSystem f;
        FakeRunner runner;
        f.addDir(kRoot);
        f.addDir(kRoot / "versions");
        addVersion(f, "1.0.0", 10);
        CurrentState s;
        s.version = "1.0.0";
        writeCurrent(f, s);
        const std::string before = f.text(kRoot / "current.json");
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitInstallLayout);
        CHECK(runner.specs.empty());
        CHECK_EQ(f.writeCount, 0);
        CHECK_STR(f.text(kRoot / "current.json"), before);
    }
    // Current version incomplete (no jvmArgs.txt): recover to the complete one.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        f.addDir(kRoot / "versions" / "2.0.0", 200);
        f.addDir(kRoot / "versions" / "2.0.0" / "app", 200);
        CurrentState s;
        s.version = "2.0.0";
        s.previous = "1.0.0";
        s.pending = true;
        s.tries = 1;
        s.startedAt = 100;
        writeCurrent(f, s);
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, 0);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
        CurrentState st = readCurrent(f);
        CHECK_STR(st.version, "1.0.0");
        CHECK(!st.pending);
        CHECK_EQ(st.tries, 0);
    }
    // No complete version at all: reject with no launch and no state mutation.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        f.addDir(kRoot / "versions" / "2.0.0", 10);
        f.addDir(kRoot / "versions" / "2.0.0" / "app", 10);
        CurrentState s;
        s.version = "2.0.0";
        writeCurrent(f, s);
        const std::string before = f.text(kRoot / "current.json");
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitNoLaunchableVersion);
        CHECK(runner.specs.empty());
        CHECK_EQ(f.writeCount, 0);
        CHECK_STR(f.text(kRoot / "current.json"), before);
    }
    // Empty or oversized jvmArgs.txt makes a version incomplete.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        addVersion(f, "2.0.0", 20, "  \n\t ");
        addVersion(f, "3.0.0", 30, std::string(MAX_JVM_ARGS_BYTES + 1, '-'));
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, 0);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
    }
    // Symlinked app directory or version directory is incomplete and never launched.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        f.addDir(kRoot / "versions" / "2.0.0", 20);
        f.addDir(kRoot / "versions" / "2.0.0" / "app", 20, /*isLink=*/true);
        f.addFile(kRoot / "versions" / "2.0.0" / "app" / "jvmArgs.txt", "-cp\n", 20);
        f.addDir(kRoot / "versions" / "3.0.0", 30, /*isLink=*/true);
        f.addDir(kRoot / "versions" / "3.0.0" / "app", 30);
        f.addFile(kRoot / "versions" / "3.0.0" / "app" / "jvmArgs.txt", "-cp\n", 30);
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, 0);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
    }
    // A symlinked versions directory is rejected outright (no traversal outside install root).
    {
        FakeFileSystem f;
        FakeRunner runner;
        f.addDir(kRoot);
        f.addDir(kRoot / "runtime");
        f.addDir(kRoot / "runtime" / "bin");
        f.addFile(kRoot / "runtime" / "bin" / "javaw.exe", "MZ");
        f.addFile(kRoot / INSTALL_MARKER_NAME, INSTALL_MARKER_CONTENT);
        f.addDir(kRoot / "versions", 0, /*isLink=*/true);
        CurrentState s;
        s.version = "1.0.0";
        writeCurrent(f, s);
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitNoLaunchableVersion);
        CHECK(runner.specs.empty());
        CHECK_EQ(f.writeCount, 0);
    }
    // A complete .tmp staging directory or current version pointing at .tmp is never launched.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        addVersion(f, "2.0.0.tmp", 500);
        addVersion(f, ".2.0.0.tmp", 500);
        CurrentState s;
        s.version = ".2.0.0.tmp";
        writeCurrent(f, s);
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, 0);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
        CHECK_EQ(runner.specs.size(), size_t(1));
        if (runner.specs.size() == 1) {
            CHECK_EQ(runner.specs[0].args[0], argFilePath("1.0.0"));
        }
    }
    // The install root is the trusted anchor and may itself be a junction/link; children stay plain.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        CurrentState s;
        s.version = "1.0.0";
        writeCurrent(f, s);
        f.nodes[FakeFileSystem::key(kRoot)].isLink = true;
        LauncherDependencies deps{f, runner, 1000};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, 0);
        CHECK_STR(r.targetVersion, "1.0.0");
        CHECK_EQ(runner.specs.size(), size_t(1));
    }
}

void testValidateJvmArgsAndLayout() {
    std::string error;
    CHECK(validateJvmArgsText(
        "-Dxmusic.xcore.dir=.\n-Dxmusic.smtc.dir=.\n-cp\n\"lib/a.jar;lib/b.jar\"\nMainKt\n", error));
    CHECK(validateJvmArgsText("-cp\nlib/a.jar\nMainKt\n", error));
    CHECK(validateJvmArgsText("-classpath=lib/a.jar\nMainKt\n", error));
    CHECK(!validateJvmArgsText("", error));
    CHECK(!validateJvmArgsText("MainKt\n", error));
    CHECK(!validateJvmArgsText("-cp\n", error));
    CHECK(!validateJvmArgsText("-cp\n\"C:/build/a.jar\"\nMainKt\n", error));
    CHECK(!validateJvmArgsText("-cp\n\"/abs/a.jar\"\nMainKt\n", error));
    CHECK(!validateJvmArgsText("-cp\n\"lib/../a.jar\"\nMainKt\n", error));
    CHECK(validateJvmArgsText("-cp\n\"lib\\a.jar;lib/b.jar\"\nMainKt\n", error));
    CHECK(!validateJvmArgsText("-cp\n\"lib:a.jar\"\nMainKt\n", error));
    CHECK(!validateJvmArgsText("-Dxmusic.xcore.dir=C:/build\n-cp\nlib/a.jar\nMainKt\n", error));
    CHECK(!validateJvmArgsText("-Dxmusic.smtc.dir=\"/opt/x\"\n-cp\nlib/a.jar\nMainKt\n", error));
    CHECK(!validateJvmArgsText(std::string(MAX_JVM_ARGS_BYTES + 1, 'a'), error));

    FakeFileSystem f;
    makeRuntime(f);
    addVersion(f, "1.0.0", 10, "-cp\nlib/a.jar\nMainKt\n");
    writeCurrent(f, CurrentState{"1.0.0", "", false, 0, 0, ""});
    LayoutValidation okLayout = validateInstallLayout(f, kRoot);
    CHECK(okLayout.ok);
    CHECK(okLayout.currentJsonPresent);
    CHECK(okLayout.currentJsonValid);
    CHECK_STR(okLayout.selectedVersion, "1.0.0");

    // Missing current.json is allowed for a fresh image; no complete version or missing runtime is not.
    f.erase(kRoot / "current.json");
    LayoutValidation fresh = validateInstallLayout(f, kRoot);
    CHECK(fresh.ok);
    CHECK(!fresh.currentJsonPresent);
    CHECK(!fresh.currentJsonValid);

    f.erase(kRoot / "runtime" / "bin" / "javaw.exe");
    CHECK(!validateInstallLayout(f, kRoot).ok);
    addVersion(f, "2.0.0", 20, "-cp\nlib/a.jar\nMainKt\n");
    f.addFile(kRoot / "runtime" / "bin" / "javaw.exe", "MZ");
    f.addFile(kRoot / "current.json", "{bad");
    LayoutValidation corrupt = validateInstallLayout(f, kRoot);
    CHECK(!corrupt.ok);
    CHECK(corrupt.currentJsonPresent);
    CHECK(!corrupt.currentJsonValid);

    // Symlink/reparse inside versions is flagged; absolute jvmArgs path is flagged.
    FakeFileSystem g;
    makeRuntime(g);
    addVersion(g, "1.0.0", 10, "-cp\nC:/build/a.jar\nMainKt\n");
    writeCurrent(g, CurrentState{"1.0.0", "", false, 0, 0, ""});
    CHECK(!validateInstallLayout(g, kRoot).ok);
    addVersion(g, "2.0.0", 10, "-cp\nlib/a.jar\nMainKt\n");
    g.addDir(kRoot / "versions" / "linked", 10, true);
    CHECK(!validateInstallLayout(g, kRoot).ok);
}

void testConfirmStartedProtocol() {
    FakeFileSystem f;
    makeRuntime(f);
    addVersion(f, "0.4.0", 10);
    addVersion(f, "0.4.1", 20);
    addVersion(f, "0.3.53", 5);
    f.addDir(kRoot / "versions" / ".0.4.2.tmp", 30);
    addVersion(f, "1.0.0", 1);
    f.addFile(kRoot / "versions" / "notes.txt", "unrelated file");
    f.addDir(kRoot / "versions" / "unrelated-dir");
    f.addDir(kRoot / "versions" / "linkdir", 1, true);
    writeCurrent(f, CurrentState{"0.4.1", "0.4.0", true, 2, 100, ""});

    ConfirmStartedResult r = confirmStarted(f, kRoot, "0.4.1", 500);
    CHECK(r.ok);
    CHECK(r.stateChanged);
    CHECK_STR(r.error, "");
    CurrentState st = readCurrent(f);
    CHECK_STR(st.version, "0.4.1");
    CHECK_STR(st.previous, "0.4.0");
    CHECK(!st.pending);
    CHECK_EQ(st.tries, 0);
    CHECK_EQ(st.startedAt, 100);
    CHECK_EQ(r.keptVersions.size(), size_t(2));
    CHECK_EQ(r.removedVersions.size(), size_t(2));  // 0.3.53 and 1.0.0
    CHECK_EQ(r.removedStaging.size(), size_t(1));
    CHECK(!f.has(kRoot / "versions" / "0.3.53"));
    CHECK(!f.has(kRoot / "versions" / "1.0.0"));
    CHECK(!f.has(kRoot / "versions" / ".0.4.2.tmp"));
    CHECK(f.has(kRoot / "versions" / "0.4.0"));
    CHECK(f.has(kRoot / "versions" / "0.4.1"));
    CHECK(f.has(kRoot / "versions" / "notes.txt"));
    CHECK(f.has(kRoot / "versions" / "unrelated-dir"));
    CHECK(f.has(kRoot / "versions" / "linkdir"));
    CHECK(!f.has(kRoot / "current.json.tmp"));

    // Second confirm is idempotent and does not rewrite current.json.
    const int writesBefore = f.writeCount;
    ConfirmStartedResult again = confirmStarted(f, kRoot, "0.4.1", 600);
    CHECK(again.ok);
    CHECK(!again.stateChanged);
    CHECK_EQ(f.writeCount, writesBefore);

    // Mismatched running version: no write, no prune.
    writeCurrent(f, CurrentState{"0.4.1", "0.4.0", true, 1, 100, ""});
    ConfirmStartedResult mismatch = confirmStarted(f, kRoot, "0.4.0", 700);
    CHECK(!mismatch.ok);
    CHECK(!mismatch.stateChanged);
    CHECK(readCurrent(f).pending);
    CHECK(!mismatch.error.empty());

    // Missing or corrupt current.json: honest failure without rewriting or pruning.
    f.erase(kRoot / "current.json");
    ConfirmStartedResult missing = confirmStarted(f, kRoot, "0.4.1", 800);
    CHECK(!missing.ok);
    CHECK(!f.has(kRoot / "current.json"));
    f.addFile(kRoot / "current.json", "{corrupt");
    ConfirmStartedResult corrupt = confirmStarted(f, kRoot, "0.4.1", 800);
    CHECK(!corrupt.ok);
    CHECK_STR(f.text(kRoot / "current.json"), "{corrupt");

    // Write failure leaves pending state intact and prunes nothing.
    writeCurrent(f, CurrentState{"0.4.1", "0.4.0", true, 1, 100, ""});
    addVersion(f, "0.2.0", 3);
    f.failReplace = true;
    ConfirmStartedResult failed = confirmStarted(f, kRoot, "0.4.1", 900);
    CHECK(!failed.ok);
    CHECK(readCurrent(f).pending);
    CHECK(f.has(kRoot / "versions" / "0.2.0"));
    f.failReplace = false;

    // Incomplete running version is refused.
    CHECK(!confirmStarted(f, kRoot, "9.9.9", 1000).ok);
    CHECK(!confirmStarted(f, kRoot, "../evil", 1000).ok);
}

bool createDirLinkForTest(const fs::path& link, const fs::path& target) {
    std::error_code ec;
#ifdef _WIN32
    // Directory junctions can be created without administrator privileges on Windows.
    std::wstring cmd = L"cmd.exe /d /s /c \"mklink /J \"" + link.wstring() + L"\" \"" + target.wstring() + L"\"\"";
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi{};
    std::vector<wchar_t> mutableCmd(cmd.begin(), cmd.end());
    mutableCmd.push_back(L'\0');
    if (!CreateProcessW(nullptr, mutableCmd.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si,
                        &pi)) {
        return false;
    }
    WaitForSingleObject(pi.hProcess, 15000);
    DWORD exitCode = 1;
    GetExitCodeProcess(pi.hProcess, &exitCode);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    ec.clear();
    return exitCode == 0 && fs::exists(fs::symlink_status(link, ec)) && !ec;
#else
    fs::create_directory_symlink(target, link, ec);
    return !ec && fs::exists(fs::symlink_status(link, ec));
#endif
}

void testOwnershipStagingAndCompleteness() {
    // Missing/invalid marker: launcher, layout validation and confirmation refuse and prune nothing.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        f.erase(kRoot / INSTALL_MARKER_NAME);
        writeCurrent(f, CurrentState{"1.0.0", "", false, 0, 0, ""});
        LauncherDependencies deps{f, runner, 100};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitInstallLayout);
        CHECK(runner.specs.empty());
        CHECK(!validateInstallLayout(f, kRoot).ok);
        addVersion(f, "0.9.0", 5);
        ConfirmStartedResult c = confirmStarted(f, kRoot, "1.0.0", 200);
        CHECK(!c.ok);
        CHECK(c.removedVersions.empty());
        CHECK(f.has(kRoot / "versions" / "0.9.0"));
        CHECK(!f.lockHeld);
    }
    // Confirmation prunes only owned ".<safe>.tmp" staging; unrelated dot and *.tmp dirs are preserved.
    {
        FakeFileSystem f;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        f.addDir(kRoot / "versions" / ".1.0.1.tmp");
        f.addDir(kRoot / "versions" / ".notes");
        f.addFile(kRoot / "versions" / ".notes" / "private", "keep");
        f.addDir(kRoot / "versions" / "notes.tmp");
        f.addFile(kRoot / "versions" / "notes.tmp" / "private", "keep2");
        f.addDir(kRoot / "versions" / ".cache.tmp");
        f.addFile(kRoot / "versions" / ".cache.tmp" / "private", "keep3");
        writeCurrent(f, CurrentState{"1.0.0", "", true, 1, 50, ""});
        ConfirmStartedResult c = confirmStarted(f, kRoot, "1.0.0", 200);
        CHECK(c.ok);
        CHECK(!f.has(kRoot / "versions" / ".1.0.1.tmp"));
        CHECK_STR(f.text(kRoot / "versions" / ".notes" / "private"), "keep");
        CHECK_STR(f.text(kRoot / "versions" / "notes.tmp" / "private"), "keep2");
        CHECK_STR(f.text(kRoot / "versions" / ".cache.tmp" / "private"), "keep3");
        CHECK(!f.has(kRoot / "current.json.tmp"));
        for (const auto& [nodeKey, node] : f.nodes) {
            CHECK(nodeKey.find(".tmp") == std::string::npos || nodeKey.find("notes.tmp") != std::string::npos ||
                  nodeKey.find(".notes") != std::string::npos || nodeKey.find(".cache.tmp") != std::string::npos);
        }
    }
    // Incomplete version (missing referenced classpath jar) is rejected for launch and recovery.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10, "-cp\nlib/a.jar\nMainKt\n");
        addVersion(f, "2.0.0", 20, "-cp\nlib/a.jar\nMainKt\n");
        f.erase(kRoot / "versions" / "2.0.0" / "app" / "lib" / "a.jar");
        LauncherDependencies deps{f, runner, 100};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, 0);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
        CHECK_STR(readCurrent(f).version, "1.0.0");
    }
    // Entry point MainKt and native artifacts referenced by jvmArgs are required.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10, "-cp\nlib/a.jar\nMainKt\n");
        addVersion(f, "2.0.0", 20, "-cp\nlib/a.jar\nNotTheMain\n");
        addVersion(f, "3.0.0", 30, "-Dxmusic.xcore.dir=.\n-cp\nlib/a.jar\nMainKt\n");
        f.erase(kRoot / "versions" / "3.0.0" / "app" / "xcore.dll");
        LauncherDependencies deps{f, runner, 100};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, 0);
        CHECK_STR(r.targetVersion, "1.0.0");
    }
    // Lock acquisition failure reports a state failure without writing or launching.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        writeCurrent(f, CurrentState{"1.0.0", "", true, 0, 0, ""});
        f.failLock = true;
        LauncherDependencies deps{f, runner, 100};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, kExitStateWriteFailed);
        CHECK(runner.specs.empty());
        CHECK_EQ(f.writeCount, 0);
        CHECK(!f.lockHeld);
    }
    // Corrupt manifest metadata makes layout invalid fail-closed.
    {
        FakeFileSystem f;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10);
        f.addFile(kRoot / "manifest.json", "null");
        writeCurrent(f, CurrentState{"1.0.0", "", false, 0, 0, ""});
        CHECK(!validateInstallLayout(f, kRoot).ok);
    }
    // Version manifest hash mismatch rejects a recovery candidate even when its jar still exists.
    {
        FakeFileSystem f;
        FakeRunner runner;
        makeRuntime(f);
        addVersion(f, "1.0.0", 10, "-cp\nlib/a.jar\nMainKt\n");
        addVersion(f, "2.0.0", 20, "-cp\nlib/a.jar\nMainKt\n");
        f.addFile(kRoot / "versions" / "2.0.0" / "version-manifest.json",
                  "{\"schemaVersion\":1,\"version\":\"2.0.0\",\"files\":["
                  "{\"path\":\"lib/a.jar\",\"sha256\":\"" +
                      xmusic::sha256Hex("wrong-content") + "\",\"size\":13},"
                  "{\"path\":\"jvmArgs.txt\",\"sha256\":\"" +
                      xmusic::sha256Hex("-cp\nlib/a.jar\nMainKt\n") + "\",\"size\":22}]}");
        LauncherDependencies deps{f, runner, 100};
        LaunchResult r = runLauncher(kRoot, {}, deps);
        CHECK_EQ(r.exitCode, 0);
        CHECK(r.recovered);
        CHECK_STR(r.targetVersion, "1.0.0");
    }
}

void testStdFileSystemRemoveTreeSafety() {
    std::error_code ec;
    ScopedDir scratch(uniqueTestDir("remove-tree"));
    const fs::path tree = scratch.path / "tree";
    fs::create_directories(tree / "nested", ec);
    std::ofstream(tree / "nested" / "file.txt") << "data";
    const fs::path fileLink = tree / "link";
    fs::create_symlink(tree / "nested" / "file.txt", fileLink, ec);
    if (!ec) {
        StdFileSystem realFs;
        std::string error;
        CHECK(!realFs.removeTree(tree, error));
        CHECK(fs::exists(tree / "nested" / "file.txt"));
        fs::remove(fileLink, ec);
    } else {
        ec.clear();  // symlink creation unavailable on this host: skip only the symlink assertion
    }
    const fs::path linkTree = scratch.path / "linked-tree";
    const fs::path outside = scratch.path / "outside";
    fs::create_directories(outside, ec);
    std::ofstream(outside / "keep.txt") << "keep";
    const bool linked = createDirLinkForTest(linkTree, outside);
    if (linked) {
        StdFileSystem realFs;
        std::string error;
        CHECK(!realFs.removeTree(linkTree, error));
        CHECK(fs::exists(outside / "keep.txt"));
        // Removing a junction entry itself is allowed only through link-aware deletion; removeTree must refuse.
#ifdef _WIN32
        RemoveDirectoryW(linkTree.c_str());
#else
        std::error_code rmEc;
        fs::remove(linkTree, rmEc);
#endif
    }
    StdFileSystem realFs;
    std::string error;
    CHECK(realFs.removeTree(tree, error));
    CHECK(!fs::exists(tree));
}

void testStdFileSystemIntegration() {
    std::error_code ec;
    ScopedDir scratch(uniqueTestDir("launcher-std"));
    const fs::path root = scratch.path / "launcher test root";
    fs::create_directories(root / "runtime" / "bin", ec);
    fs::create_directories(root / "versions" / "1.0.0" / "app" / "lib", ec);
    fs::create_directories(root / "versions" / "2.0.0" / "app" / "lib", ec);
    CHECK(!ec);
    auto touch = [](const fs::path& path, const std::string& data) {
        std::ofstream out(path, std::ios::binary | std::ios::trunc);
        out << data;
    };
    touch(root / "runtime" / "bin" / "javaw.exe", "MZ");
    touch(root / INSTALL_MARKER_NAME, INSTALL_MARKER_CONTENT);
    touch(root / "versions" / "1.0.0" / "app" / "jvmArgs.txt", "-cp\nlib/a.jar\nMainKt\n");
    touch(root / "versions" / "1.0.0" / "app" / "lib" / "a.jar", "jar1");
    touch(root / "versions" / "2.0.0" / "app" / "jvmArgs.txt", "-cp\nlib/a.jar\nMainKt\n");
    touch(root / "versions" / "2.0.0" / "app" / "lib" / "a.jar", "jar2");
    touch(root / "current.json", "{corrupt");
    std::error_code timeEc;
    fs::last_write_time(root / "versions" / "1.0.0", fs::last_write_time(root / "versions" / "1.0.0", timeEc) +
                                                           std::chrono::seconds(10),
                        timeEc);
    fs::last_write_time(root / "versions" / "2.0.0",
                        fs::last_write_time(root / "versions" / "2.0.0", timeEc) + std::chrono::seconds(20), timeEc);

    StdFileSystem realFs;
    FakeRunner runner;
    LauncherDependencies deps{realFs, runner, 4242};
    LaunchResult r = runLauncher(root, {"--after-update"}, deps);
    CHECK_EQ(r.exitCode, 0);
    CHECK(r.recovered);
    CHECK_STR(r.targetVersion, "2.0.0");
    CHECK_EQ(runner.specs.size(), size_t(1));
    if (runner.specs.size() == 1) {
        CHECK(runner.specs[0].workingDirectory == root / "versions" / "2.0.0" / "app");
        CHECK(runner.specs[0].installRoot == root);
        CHECK_STR(runner.specs[0].launchVersion, "2.0.0");
        CHECK_EQ(runner.specs[0].args.size(), size_t(2));
        if (runner.specs[0].args.size() == 2) {
            CHECK_STR(runner.specs[0].args[0],
                      "@" + (root / "versions" / "2.0.0" / "app" / "jvmArgs.txt").u8string());
            CHECK_STR(runner.specs[0].args[1], "--after-update");
        }
    }
    std::string raw;
    std::string err;
    CHECK(realFs.readFileCapped(root / "current.json", MAX_CURRENT_JSON_BYTES, raw, err) == ReadStatus::Ok);
    CurrentState st;
    CHECK(parseCurrentJson(raw, st, err));
    CHECK_STR(st.version, "2.0.0");
    CHECK_STR(st.previous, "1.0.0");
    CHECK(!st.pending);
    CHECK_EQ(st.startedAt, 4242);
    CHECK(!fs::exists(root / "current.json.tmp"));
    // No shared fixed temp files were created; only the installation lock may exist.
    for (const auto& entry : fs::directory_iterator(root)) {
        const std::string name = entry.path().filename().u8string();
        CHECK(name != "current.json.tmp");
        CHECK(name.find(".tmp") == std::string::npos);
    }

    // Next launch is steady state and succeeds using the repaired current.json.
    runner.specs.clear();
    LauncherDependencies deps2{realFs, runner, 4250};
    r = runLauncher(root, {}, deps2);
    CHECK_EQ(r.exitCode, 0);
    CHECK(!r.recovered);
    CHECK_STR(r.targetVersion, "2.0.0");
    CHECK_EQ(runner.specs.size(), size_t(1));

    // Missing classpath jar makes a version incomplete and must not be selected for recovery.
    fs::remove(root / "versions" / "2.0.0" / "app" / "lib" / "a.jar", ec);
    fs::remove(root / "current.json", ec);
    FakeRunner runner2;
    LauncherDependencies deps3{realFs, runner2, 4260};
    r = runLauncher(root, {}, deps3);
    CHECK_EQ(r.exitCode, 0);
    CHECK(r.recovered);
    CHECK_STR(r.targetVersion, "1.0.0");
}

}  // namespace

int main() {
    testParserAndSerializer();
    testSafeVersionNames();
    testPendingDecisionTable();
    testCorruptCurrentJsonRecovery();
    testRecoverySelectionRules();
    testTwoLaunchesWithinGapOneAttempt();
    testThirdSeparatedAttemptRollsBack();
    testRollbackUnavailableKeepsPendingVersion();
    testAtomicWriteFailureLeavesPreviousIntact();
    testArgumentPassthroughAndExitCode();
    testMissingLayoutAndIncompleteVersions();
    testValidateJvmArgsAndLayout();
    testConfirmStartedProtocol();
    testOwnershipStagingAndCompleteness();
    testStdFileSystemRemoveTreeSafety();
    testStdFileSystemIntegration();

    std::cout << "launcher_tests: " << (g_checks - g_failures) << "/" << g_checks << " checks passed"
              << (g_failures == 0 ? "\n" : ", " + std::to_string(g_failures) + " FAILED\n");
    return g_failures == 0 ? 0 : 1;
}
