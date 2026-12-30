// Portable tests for the xMusic installer core (Wave 5a).
//
// Uses an in-memory fake filesystem with injected stage/replace/rename failures and locks, plus one real
// StdInstallerFs temp-directory integration test. No real processes, registry, profile or user data are touched.

#include "installer_core.h"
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

namespace fs = std::filesystem;
using namespace xmusic::installer;
using namespace xmusic::launcher;

namespace {

int g_checks = 0;
int g_failures = 0;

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

struct FakeNode {
    bool isDir = false;
    bool isLink = false;
    std::string data;
};

struct SimulatedCrash {
    std::string where;
};

class FakeInstallerFs final : public InstallerFs {
public:
    std::map<std::string, FakeNode> nodes;
    std::string failCopyTreeFor;
    std::string failCopyFileFor;
    std::string failRenameFor;
    std::string failReplaceFor;
    std::string failWriteFor;
    std::string lockedSubstring;
    std::string crashAfterRenameFor;
    std::string crashAfterReplaceFor;
    int crashRenameSkip = 0;
    int crashReplaceSkip = 0;
    bool lockHeld = false;
    bool failLock = false;
    int replaceCalls = 0;

    static std::string key(const fs::path& p) { return p.lexically_normal().generic_u8string(); }

    void addDir(const fs::path& p, bool link = false) {
        nodes[key(p)] = FakeNode{true, link, ""};
    }
    void addFile(const fs::path& p, const std::string& data, bool link = false) {
        nodes[key(p)] = FakeNode{false, link, data};
    }
    void addLink(const fs::path& p) { nodes[key(p)] = FakeNode{false, true, ""}; }
    bool has(const fs::path& p) const { return nodes.find(key(p)) != nodes.end(); }
    std::string text(const fs::path& p) const {
        auto it = nodes.find(key(p));
        return it == nodes.end() ? std::string() : it->second.data;
    }
    void erase(const fs::path& p) { nodes.erase(key(p)); }
    bool isLinkNode(const fs::path& p) const {
        auto it = nodes.find(key(p));
        return it != nodes.end() && it->second.isLink;
    }

    bool exists(const fs::path& path) override { return has(path); }
    bool isDirectory(const fs::path& path) override {
        auto it = nodes.find(key(path));
        return it != nodes.end() && it->second.isDir && !it->second.isLink;
    }
    bool isRegularFile(const fs::path& path) override {
        auto it = nodes.find(key(path));
        return it != nodes.end() && !it->second.isDir && !it->second.isLink;
    }
    bool isLink(const fs::path& path) override {
        auto it = nodes.find(key(path));
        return it != nodes.end() && it->second.isLink;
    }
    bool listDirectory(const fs::path& path, std::vector<std::string>& names, std::string& error) override {
        names.clear();
        error.clear();
        if (!isDirectory(path)) {
            error = "not a plain directory";
            return false;
        }
        const std::string dirKey = key(path);
        for (const auto& [nodeKey, node] : nodes) {
            if (nodeKey == dirKey) continue;
            fs::path nodePath = fs::u8path(nodeKey);
            if (key(nodePath.parent_path()) != dirKey) continue;
            names.push_back(nodePath.filename().generic_string());
        }
        return true;
    }
    bool createDirectory(const fs::path& path, std::string& error) override {
        error.clear();
        if (isDirectory(path)) return true;
        if (exists(path)) {
            error = "entry already exists";
            return false;
        }
        const fs::path parent = path.parent_path();
        if (!parent.empty() && parent != parent.root_path() && !isDirectory(parent)) {
            if (!createDirectory(parent, error)) return false;
        }
        addDir(path);
        return true;
    }
    bool copyFile(const fs::path& src, const fs::path& dst, std::string& error) override {
        error.clear();
        if (!failCopyFileFor.empty() && (key(src).find(failCopyFileFor) != std::string::npos ||
                                         key(dst).find(failCopyFileFor) != std::string::npos)) {
            error = "injected copyFile failure";
            failCopyFileFor.clear();
            return false;
        }
        if (!isRegularFile(src)) {
            error = "source not plain regular file";
            return false;
        }
        if (exists(dst)) {
            error = "destination exists";
            return false;
        }
        nodes[key(dst)] = nodes[key(src)];
        return true;
    }
    bool copyTree(const fs::path& src, const fs::path& dst, std::string& error) override {
        error.clear();
        if (!failCopyTreeFor.empty() && (key(src).find(failCopyTreeFor) != std::string::npos ||
                                         key(dst).find(failCopyTreeFor) != std::string::npos)) {
            error = "injected copyTree failure";
            failCopyTreeFor.clear();
            return false;
        }
        if (!isDirectory(src)) {
            error = "source not plain directory";
            return false;
        }
        if (exists(dst)) {
            error = "destination exists";
            return false;
        }
        const std::string srcPrefix = key(src) + "/";
        for (const auto& [nodeKey, node] : nodes) {
            if (nodeKey.rfind(srcPrefix, 0) == 0 && node.isLink) {
                error = "source contains link";
                return false;
            }
        }
        addDir(dst);
        std::map<std::string, FakeNode> additions;
        for (const auto& [nodeKey, node] : nodes) {
            if (nodeKey.rfind(srcPrefix, 0) != 0) continue;
            const std::string suffix = nodeKey.substr(srcPrefix.size());
            additions[key(dst) + "/" + suffix] = node;
        }
        for (auto& [nodeKey, node] : additions) nodes[nodeKey] = node;
        return true;
    }
    bool renamePath(const fs::path& src, const fs::path& dst, std::string& error) override {
        error.clear();
        if (!failRenameFor.empty() && (key(src).find(failRenameFor) != std::string::npos ||
                                       key(dst).find(failRenameFor) != std::string::npos)) {
            error = "injected rename failure";
            failRenameFor.clear();
            return false;
        }
        if (!exists(src)) {
            error = "source missing";
            return false;
        }
        if (exists(dst)) {
            error = "destination exists";
            return false;
        }
        const std::string srcKey = key(src);
        const std::string dstKey = key(dst);
        const std::string prefix = srcKey + "/";
        std::map<std::string, FakeNode> moved;
        for (auto it = nodes.begin(); it != nodes.end();) {
            if (it->first == srcKey) {
                moved[dstKey] = it->second;
                it = nodes.erase(it);
            } else if (it->first.rfind(prefix, 0) == 0) {
                moved[dstKey + "/" + it->first.substr(prefix.size())] = it->second;
                it = nodes.erase(it);
            } else {
                ++it;
            }
        }
        for (auto& [k, node] : moved) nodes[k] = node;
        if (!crashAfterRenameFor.empty() && (srcKey.find(crashAfterRenameFor) != std::string::npos ||
                                             dstKey.find(crashAfterRenameFor) != std::string::npos)) {
            if (crashRenameSkip > 0) {
                --crashRenameSkip;
            } else {
                throw SimulatedCrash{"rename:" + dstKey};
            }
        }
        return true;
    }
    bool replaceFile(const fs::path& tmpFile, const fs::path& dst, std::string& error) override {
        error.clear();
        ++replaceCalls;
        if (!failReplaceFor.empty() && (key(dst).find(failReplaceFor) != std::string::npos ||
                                        key(tmpFile).find(failReplaceFor) != std::string::npos)) {
            error = "injected replace failure";
            failReplaceFor.clear();
            return false;
        }
        if (!isRegularFile(tmpFile)) {
            error = "tmp missing";
            return false;
        }
        if (exists(dst)) {
            if (isLink(dst) || !isRegularFile(dst)) {
                error = "destination not a plain file";
                return false;
            }
        }
        FakeNode copy = nodes[key(tmpFile)];
        nodes.erase(key(tmpFile));
        nodes[key(dst)] = copy;
        if (!crashAfterReplaceFor.empty() && (key(dst).find(crashAfterReplaceFor) != std::string::npos ||
                                              key(tmpFile).find(crashAfterReplaceFor) != std::string::npos)) {
            if (crashReplaceSkip > 0) {
                --crashReplaceSkip;
            } else {
                throw SimulatedCrash{"replace:" + key(dst)};
            }
        }
        return true;
    }
    bool removeTree(const fs::path& path, std::string& error) override {
        error.clear();
        if (!exists(path)) return true;
        if (isLink(path)) {
            error = "refusing link";
            return false;
        }
        const std::string rootKey = key(path);
        const std::string prefix = rootKey + "/";
        for (const auto& [nodeKey, node] : nodes) {
            if ((nodeKey == rootKey || nodeKey.rfind(prefix, 0) == 0) && node.isLink) {
                error = "refusing tree containing link";
                return false;
            }
        }
        for (auto it = nodes.begin(); it != nodes.end();) {
            if (it->first == rootKey || it->first.rfind(prefix, 0) == 0) {
                it = nodes.erase(it);
            } else {
                ++it;
            }
        }
        return true;
    }
    bool writeFile(const fs::path& path, const std::string& data, std::string& error) override {
        error.clear();
        if (!failWriteFor.empty() && key(path).find(failWriteFor) != std::string::npos) {
            error = "injected write failure";
            failWriteFor.clear();
            return false;
        }
        const fs::path parent = path.parent_path();
        if (!parent.empty() && !isDirectory(parent)) {
            error = "parent directory missing";
            return false;
        }
        addFile(path, data);
        return true;
    }
    bool writeFileExclusive(const fs::path& path, const std::string& data, std::string& error) override {
        error.clear();
        if (!failWriteFor.empty() && key(path).find(failWriteFor) != std::string::npos) {
            error = "injected write failure";
            return false;
        }
        if (exists(path)) {
            error = "destination exists";
            return false;
        }
        const fs::path parent = path.parent_path();
        if (!parent.empty() && !isDirectory(parent)) {
            error = "parent directory missing";
            return false;
        }
        addFile(path, data);
        return true;
    }
    bool hashFileSha256(const fs::path& path, uint64_t maxBytes, std::string& outHex, uint64_t& outSize,
                        std::string& error) override {
        outHex.clear();
        outSize = 0;
        error.clear();
        if (!isRegularFile(path)) {
            error = "not a plain regular file";
            return false;
        }
        const std::string data = text(path);
        if (data.size() > maxBytes) {
            error = "file exceeds size limit";
            return false;
        }
        outSize = data.size();
        outHex = xmusic::sha256Hex(data);
        return true;
    }
    bool canonicalPath(const fs::path& path, fs::path& out, std::string& error) override {
        error.clear();
        out = path.lexically_normal();
        return true;
    }
    bool acquireInstallLock(const fs::path& root, std::string& error) override {
        error.clear();
        if (failLock || lockHeld) {
            error = "injected lock failure";
            return false;
        }
        if (!isDirectory(root)) {
            error = "root missing";
            return false;
        }
        lockHeld = true;
        return true;
    }
    void releaseInstallLock(const fs::path& root) override {
        (void)root;
        lockHeld = false;
    }
    bool readFileCapped(const fs::path& path, size_t maxBytes, std::string& out, std::string& error) override {
        out.clear();
        error.clear();
        if (!isRegularFile(path)) {
            error = "not a plain file";
            return false;
        }
        if (text(path).size() > maxBytes) {
            error = "too large";
            return false;
        }
        out = text(path);
        return true;
    }
    bool isLocked(const fs::path& path, std::string& error) override {
        error.clear();
        if (!lockedSubstring.empty() && key(path).find(lockedSubstring) != std::string::npos) return true;
        return false;
    }
};

fs::path fixtureBase() { return fs::temp_directory_path() / "xmusic-installer-fixtures"; }
const fs::path kRoot = fixtureBase() / "install";
fs::path fx(const std::string& name) { return fixtureBase() / name; }

const std::string kJvmArgs = "-Dxmusic.xcore.dir=.\n-Dxmusic.smtc.dir=.\n-cp\n\"lib/a.jar\"\nMainKt\n";

void buildFakeManifest(FakeInstallerFs& f, const fs::path& src, const std::string& version) {
    const std::string prefix = FakeInstallerFs::key(src) + "/";
    std::vector<std::pair<std::string, const FakeNode*>> entries;
    for (const auto& [nodeKey, node] : f.nodes) {
        if (nodeKey.rfind(prefix, 0) != 0) continue;
        const std::string rel = nodeKey.substr(prefix.size());
        if (rel == "manifest.json") continue;
        if (node.isDir || node.isLink) continue;
        entries.emplace_back(rel, &node);
    }
    std::sort(entries.begin(), entries.end(), [](const auto& a, const auto& b) { return a.first < b.first; });
    std::string filesJson;
    std::string appFilesJson;
    const std::string appPrefix = "versions/" + version + "/app/";
    std::string runtimeHashInput;
    std::string launcherSha;
    uint64_t launcherSize = 0;
    std::string uninstallerSha;
    uint64_t uninstallerSize = 0;
    bool hasUninstaller = false;
    auto shaOf = [](const std::string& data) { return xmusic::sha256Hex(data); };
    for (size_t i = 0; i < entries.size(); ++i) {
        const auto& [rel, node] = entries[i];
        const std::string sha = shaOf(node->data);
        const std::string obj = "{\"path\":\"" + rel + "\",\"sha256\":\"" + sha + "\",\"size\":" +
                                std::to_string(node->data.size()) + "}";
        if (!filesJson.empty()) filesJson += ",";
        filesJson += obj;
        if (rel.rfind(appPrefix, 0) == 0) {
            if (!appFilesJson.empty()) appFilesJson += ",";
            appFilesJson += obj;
        }
        if (rel.rfind("runtime/", 0) == 0) {
            runtimeHashInput += sha + "  " + rel.substr(std::string("runtime/").size()) + "\n";
        }
        if (rel == "xMusic.exe") {
            launcherSha = sha;
            launcherSize = node->data.size();
        }
        if (rel == "Uninstall xMusic.exe") {
            uninstallerSha = sha;
            uninstallerSize = node->data.size();
            hasUninstaller = true;
        }
    }
    const std::string runtimeSha = shaOf(runtimeHashInput);
    std::string manifest = "{\"schemaVersion\":1,\"kind\":\"full\",\"version\":\"" + version + "\",";
    manifest += "\"runtime\":{\"path\":\"runtime\",\"entrypoint\":\"runtime/bin/javaw.exe\",\"sha256\":\"" +
                runtimeSha + "\"},";
    manifest += "\"app\":{\"path\":\"versions/" + version + "/app\",\"argFile\":\"versions/" + version +
                "/app/jvmArgs.txt\",\"files\":[" + appFilesJson + "]},";
    manifest += "\"launcher\":{\"path\":\"xMusic.exe\",\"sha256\":\"" + launcherSha + "\",\"size\":" +
                std::to_string(launcherSize) + "},";
    if (hasUninstaller) {
        manifest += "\"uninstaller\":{\"path\":\"Uninstall xMusic.exe\",\"sha256\":\"" + uninstallerSha +
                    "\",\"size\":" + std::to_string(uninstallerSize) + "},";
    }
    manifest += "\"files\":[" + filesJson + "]}\n";
    f.addFile(src / "manifest.json", manifest);
}

void makeRelease(FakeInstallerFs& f, const fs::path& src, const std::string& version,
                 const std::string& marker = "v1", const std::string& runtimeMarker = "") {
    const std::string runtimeTag = runtimeMarker.empty() ? marker : runtimeMarker;
    f.addDir(src);
    f.addDir(src / "runtime");
    f.addDir(src / "runtime" / "bin");
    f.addFile(src / "runtime" / "bin" / "javaw.exe", "jre-" + runtimeTag);
    f.addDir(src / "versions");
    f.addDir(src / "versions" / version);
    f.addDir(src / "versions" / version / "app");
    f.addDir(src / "versions" / version / "app" / "lib");
    f.addFile(src / "versions" / version / "app" / "lib" / "a.jar", "jar-" + marker);
    f.addFile(src / "versions" / version / "app" / "jvmArgs.txt", kJvmArgs);
    f.addFile(src / "versions" / version / "app" / "xcore.dll", "xcore-" + marker);
    f.addFile(src / "versions" / version / "app" / "win_smtc.dll", "smtc-" + marker);
    f.addFile(src / "xMusic.exe", "launcher-" + marker);
    f.addFile(src / "Uninstall xMusic.exe", "uninstaller-" + marker);
    f.addFile(src / INSTALL_MARKER_NAME, INSTALL_MARKER_CONTENT);
    buildFakeManifest(f, src, version);
}

CurrentState readState(const FakeInstallerFs& f, const fs::path& root = kRoot) {
    CurrentState state;
    std::string error;
    CHECK(parseCurrentJson(f.text(root / "current.json"), state, error));
    return state;
}

void testFreshInstallPreservesUnrelatedFiles() {
    FakeInstallerFs f;
    makeRelease(f, fx("release-1"), "1.0.0", "v1");
    f.addDir(kRoot);
    f.addFile(kRoot / "notes.txt", "user notes");
    f.addDir(kRoot / "models");
    f.addFile(kRoot / "models" / "voice.bin", "model");

    InstallRequest req;
    req.sourceImage = fx("release-1");
    req.installRoot = kRoot;
    req.version = "1.0.0";
    req.nowSeconds = 1234;
    InstallResult r = installRelease(f, req);
    CHECK(r.ok);
    CHECK(r.freshInstall);
    CHECK(!r.upgraded);
    CHECK(r.launcherReplaced);
    CHECK(r.runtimeReplaced);
    CHECK_STR(r.error, "");
    CHECK_STR(f.text(kRoot / "xMusic.exe"), "launcher-v1");
    CHECK_STR(f.text(kRoot / "runtime" / "bin" / "javaw.exe"), "jre-v1");
    CHECK_STR(f.text(kRoot / "versions" / "1.0.0" / "app" / "lib" / "a.jar"), "jar-v1");
    CHECK_STR(f.text(kRoot / "notes.txt"), "user notes");
    CHECK_STR(f.text(kRoot / "models" / "voice.bin"), "model");
    CurrentState st = readState(f);
    CHECK_STR(st.version, "1.0.0");
    CHECK_STR(st.previous, "");
    CHECK(!st.pending);
    CHECK_EQ(st.tries, 0);
    CHECK_EQ(st.startedAt, 1234);
    CHECK_STR(st.rolledBackFrom, "");
    // No leftover staging/backup files at root.
    for (const auto& [nodeKey, node] : f.nodes) {
        CHECK(nodeKey.find(".new.tmp") == std::string::npos);
        CHECK(nodeKey.find(".old.tmp") == std::string::npos);
        CHECK(nodeKey.find("current.json.tmp") == std::string::npos);
    }
}

void testRepeatedUpgradesAndPruning() {
    FakeInstallerFs f;
    makeRelease(f, fx("r100"), "1.0.0", "v1");
    makeRelease(f, fx("r101"), "1.0.1", "v2");
    makeRelease(f, fx("r102"), "1.0.2", "v3");
    f.addDir(kRoot);
    f.addFile(kRoot / "unrelated.txt", "keep");

    InstallRequest req;
    req.installRoot = kRoot;
    req.version = "1.0.0";
    req.sourceImage = fx("r100");
    CHECK(installRelease(f, req).ok);

    req.version = "1.0.1";
    req.sourceImage = fx("r101");
    InstallResult up1 = installRelease(f, req);
    CHECK(up1.ok);
    CHECK(up1.upgraded);
    CHECK(!up1.freshInstall);
    CHECK_STR(up1.previousVersion, "1.0.0");
    CurrentState st1 = readState(f);
    CHECK_STR(st1.version, "1.0.1");
    CHECK_STR(st1.previous, "1.0.0");
    CHECK(st1.pending);
    CHECK_EQ(st1.tries, 0);
    CHECK_EQ(st1.startedAt, 0);
    CHECK(f.has(kRoot / "versions" / "1.0.0"));
    CHECK(f.has(kRoot / "versions" / "1.0.1"));
    CHECK_STR(f.text(kRoot / "versions" / "1.0.0" / "app" / "lib" / "a.jar"), "jar-v1");
    CHECK_STR(f.text(kRoot / "xMusic.exe"), "launcher-v2");

    req.version = "1.0.2";
    req.sourceImage = fx("r102");
    InstallResult up2 = installRelease(f, req);
    CHECK(up2.ok);
    // Pending B was never confirmed: the last confirmed version A stays the rollback target and pruning waits
    // for confirmation.
    CHECK_STR(up2.previousVersion, "1.0.0");
    CurrentState st2 = readState(f);
    CHECK_STR(st2.version, "1.0.2");
    CHECK_STR(st2.previous, "1.0.0");
    CHECK(st2.pending);
    CHECK(f.has(kRoot / "versions" / "1.0.0"));
    CHECK(f.has(kRoot / "versions" / "1.0.1"));
    CHECK(f.has(kRoot / "versions" / "1.0.2"));
    CHECK(up2.prunedVersions.empty());
    CHECK_STR(f.text(kRoot / "unrelated.txt"), "keep");
    // Confirmation (launcher_core/Kotlin) later prunes B; install-time must defer all pruning.

    // Reinstalling the same version replaces the image without losing the rollback target.
    makeRelease(f, fx("r102b"), "1.0.2", "v3b");
    req.sourceImage = fx("r102b");
    InstallResult reinstall = installRelease(f, req);
    CHECK(reinstall.ok);
    CHECK_STR(f.text(kRoot / "versions" / "1.0.2" / "app" / "lib" / "a.jar"), "jar-v3b");
    CurrentState st3 = readState(f);
    CHECK_STR(st3.previous, "1.0.0");
    CHECK(st3.pending);
}

void testInvalidVersionsAndSourcesRejected() {
    FakeInstallerFs f;
    makeRelease(f, fx("r1"), "1.0.0");
    f.addDir(kRoot);
    f.addFile(kRoot / "unrelated.txt", "keep");
    InstallRequest req;
    req.sourceImage = fx("r1");
    req.installRoot = kRoot;
    for (const std::string bad : {"", "../evil", ".1.0.0", "1.0.0.tmp", "CON", "a/b", "bad name"}) {
        req.version = bad;
        InstallResult r = installRelease(f, req);
        CHECK(!r.ok);
        CHECK(!r.error.empty());
    }
    // Source image missing its requested version/app or runtime.
    req.version = "2.0.0";
    CHECK(!installRelease(f, req).ok);
    req.version = "1.0.0";
    FakeInstallerFs noRuntime;
    makeRelease(noRuntime, fx("r1"), "1.0.0");
    noRuntime.erase(fx("r1") / "runtime" / "bin" / "javaw.exe");
    CHECK(!installRelease(noRuntime, req).ok);
    FakeInstallerFs absArgs;
    makeRelease(absArgs, fx("r1"), "1.0.0");
    absArgs.addFile(fx("r1") / "versions" / "1.0.0" / "app" / "jvmArgs.txt",
                    "-cp\n\"C:/build/a.jar\"\nMainKt\n");
    CHECK(!installRelease(absArgs, req).ok);
    FakeInstallerFs linkSource;
    makeRelease(linkSource, fx("r1"), "1.0.0");
    linkSource.addLink(fx("r1") / "versions" / "1.0.0" / "app" / "lib" / "evil");
    CHECK(!installRelease(linkSource, req).ok);
    // Root and source overlap rejected.
    req.sourceImage = kRoot;
    CHECK(!installRelease(f, req).ok);
    // Nothing changed in the install root.
    CHECK_STR(f.text(kRoot / "unrelated.txt"), "keep");
    CHECK(!f.has(kRoot / "current.json"));
    CHECK(!f.has(kRoot / "xMusic.exe"));
}

void testInterruptedInstallCleansStaleStaging() {
    FakeInstallerFs f;
    makeRelease(f, fx("r1"), "1.0.0", "v1");
    makeRelease(f, fx("r2"), "1.0.1", "v2");
    f.addDir(kRoot);
    f.addFile(kRoot / INSTALL_MARKER_NAME, INSTALL_MARKER_CONTENT);
    f.addDir(kRoot / "versions");
    f.addDir(kRoot / "versions" / ".1.0.1.tmp");
    f.addDir(kRoot / "versions" / ".1.0.1.tmp" / "app");
    f.addFile(kRoot / "versions" / ".1.0.1.tmp" / "app" / "partial", "partial");
    f.addDir(kRoot / ".xmusic-runtime.new.tmp");
    f.addFile(kRoot / ".xmusic-runtime.new.tmp" / "partial", "partial");
    f.addFile(kRoot / "current.json.tmp", "stale");
    f.addFile(kRoot / "unrelated.txt", "keep");
    InstallRequest req;
    req.sourceImage = fx("r1");
    req.installRoot = kRoot;
    req.version = "1.0.0";
    CHECK(installRelease(f, req).ok);
    CHECK(!f.has(kRoot / "versions" / ".1.0.1.tmp"));
    CHECK(!f.has(kRoot / ".xmusic-runtime.new.tmp"));
    CHECK(!f.has(kRoot / "current.json.tmp"));
    CHECK(f.has(kRoot / "unrelated.txt"));
    CHECK(f.has(kRoot / "versions" / "1.0.0"));

    // Upgrade after a simulated interruption that left a stale new-version staging directory.
    f.addDir(kRoot / "versions" / ".1.0.1.tmp");
    f.addFile(kRoot / "versions" / ".1.0.1.tmp" / "leftover", "x");
    req.sourceImage = fx("r2");
    req.version = "1.0.1";
    InstallResult up = installRelease(f, req);
    CHECK(up.ok);
    CHECK(!f.has(kRoot / "versions" / ".1.0.1.tmp"));
    CHECK_STR(readState(f).version, "1.0.1");
}

void testRecoverInterruptedCommitState() {
    // Interrupted same-version reinstall: old runtime/launcher/version moved to our backup names and the new
    // staging dir left over; the next install must restore the backups first and then complete cleanly.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r1b"), "1.0.0", "v1b");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        std::string err;
        CHECK(f.renamePath(kRoot / "runtime", kRoot / ".xmusic-runtime.old.tmp", err));
        CHECK(f.renamePath(kRoot / "xMusic.exe", kRoot / ".xMusic.exe.old.tmp", err));
        CHECK(f.renamePath(kRoot / "versions" / "1.0.0", kRoot / "versions" / ".1.0.0.old.tmp", err));
        f.addDir(kRoot / "versions" / ".1.0.0.tmp");
        f.addFile(kRoot / "versions" / ".1.0.0.tmp" / "partial", "partial");
        req.sourceImage = fx("r1b");
        InstallResult r = installRelease(f, req);
        CHECK(r.ok);
        CHECK_STR(r.error, "");
        CHECK_STR(readState(f).version, "1.0.0");
        CHECK_STR(f.text(kRoot / "xMusic.exe"), "launcher-v1b");
        CHECK_STR(f.text(kRoot / "runtime" / "bin" / "javaw.exe"), "jre-v1b");
        CHECK_STR(f.text(kRoot / "versions" / "1.0.0" / "app" / "lib" / "a.jar"), "jar-v1b");
        CHECK(!f.has(kRoot / ".xmusic-runtime.old.tmp"));
        CHECK(!f.has(kRoot / ".xMusic.exe.old.tmp"));
        CHECK(!f.has(kRoot / "versions" / ".1.0.0.old.tmp"));
        CHECK(!f.has(kRoot / "versions" / ".1.0.0.tmp"));
    }
    // Interrupted upgrade: runtime + launcher moved aside while current.json still selects the old version.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        std::string err;
        CHECK(f.renamePath(kRoot / "runtime", kRoot / ".xmusic-runtime.old.tmp", err));
        CHECK(f.renamePath(kRoot / "xMusic.exe", kRoot / ".xMusic.exe.old.tmp", err));
        f.addDir(kRoot / ".xmusic-runtime.new.tmp");
        f.addDir(kRoot / "versions" / ".1.0.1.tmp");
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        InstallResult r = installRelease(f, req);
        CHECK(r.ok);
        CHECK_STR(r.previousVersion, "1.0.0");
        CurrentState st = readState(f);
        CHECK_STR(st.version, "1.0.1");
        CHECK_STR(st.previous, "1.0.0");
        CHECK(st.pending);
        CHECK(f.has(kRoot / "versions" / "1.0.0"));
        CHECK(f.has(kRoot / "versions" / "1.0.1"));
        CHECK(!f.has(kRoot / ".xmusic-runtime.old.tmp"));
        CHECK(!f.has(kRoot / ".xmusic-runtime.new.tmp"));
    }
}

void testLockedFileDetection() {
    FakeInstallerFs f;
    makeRelease(f, fx("r1"), "1.0.0", "v1");
    makeRelease(f, fx("r2"), "1.0.1", "v2");
    InstallRequest req;
    req.sourceImage = fx("r1");
    req.installRoot = kRoot;
    req.version = "1.0.0";
    CHECK(installRelease(f, req).ok);
    req.sourceImage = fx("r2");
    req.version = "1.0.1";

    for (const std::string locked : {"xMusic.exe", "runtime/bin/javaw.exe", "current.json"}) {
        f.lockedSubstring = locked;
        InstallResult r = installRelease(f, req);
        CHECK(!r.ok);
        CHECK(r.error.find("locked") != std::string::npos);
        CurrentState st = readState(f);
        CHECK_STR(st.version, "1.0.0");
        CHECK_STR(f.text(kRoot / "xMusic.exe"), "launcher-v1");
        CHECK(!f.has(kRoot / "versions" / "1.0.1"));
    }
    // Locked file inside the same version being reinstalled is also detected.
    f.lockedSubstring = "versions/1.0.0/app/lib/a.jar";
    req.sourceImage = fx("r1");
    req.version = "1.0.0";
    InstallResult same = installRelease(f, req);
    CHECK(!same.ok);
    CHECK(same.error.find("locked") != std::string::npos);
    CHECK_STR(readState(f).version, "1.0.0");

    f.lockedSubstring.clear();
    req.sourceImage = fx("r2");
    req.version = "1.0.1";
    CHECK(installRelease(f, req).ok);
    CHECK_STR(readState(f).version, "1.0.1");
}

void assertOldInstallIntact(const FakeInstallerFs& f) {
    CurrentState st = readState(f);
    CHECK_STR(st.version, "1.0.0");
    CHECK_STR(st.previous, "");
    CHECK(!st.pending);
    CHECK_STR(f.text(kRoot / "xMusic.exe"), "launcher-v1");
    CHECK_STR(f.text(kRoot / "runtime" / "bin" / "javaw.exe"), "jre-v1");
    CHECK_STR(f.text(kRoot / "versions" / "1.0.0" / "app" / "lib" / "a.jar"), "jar-v1");
    CHECK(!f.has(kRoot / "versions" / "1.0.1"));
    CHECK(!f.has(kRoot / "current.json.tmp"));
    for (const auto& [nodeKey, node] : f.nodes) {
        CHECK(nodeKey.find(".new.tmp") == std::string::npos);
        CHECK(nodeKey.find(".old.tmp") == std::string::npos);
    }
}

void testFailedActivationRollsBack() {
    // Failure while staging runtime copy.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        f.failCopyTreeFor = "runtime";
        InstallResult r = installRelease(f, req);
        CHECK(!r.ok);
        assertOldInstallIntact(f);
    }
    // Failure while replacing the launcher after version/runtime were promoted.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        f.failReplaceFor = "xMusic.exe";
        InstallResult r = installRelease(f, req);
        CHECK(!r.ok);
        assertOldInstallIntact(f);
    }
    // Failure while activating current.json after all files were promoted.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        f.failReplaceFor = "current.json";
        InstallResult r = installRelease(f, req);
        CHECK(!r.ok);
        assertOldInstallIntact(f);
    }
    // Failure writing current.json.tmp.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        f.failWriteFor = ".current.json.";
        InstallResult r = installRelease(f, req);
        CHECK(!r.ok);
        assertOldInstallIntact(f);
    }
    // Failure moving existing runtime aside restores promoted version.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        f.failRenameFor = ".xmusic-runtime.";
        InstallResult r = installRelease(f, req);
        CHECK(!r.ok);
        assertOldInstallIntact(f);
    }
}

void testUninstallPreservesByDefaultAndWipeRequiresConsent() {
    FakeInstallerFs f;
    makeRelease(f, fx("r1"), "1.0.0", "v1");
    InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
    CHECK(installRelease(f, req).ok);
    f.addFile(kRoot / "unrelated.txt", "keep");
    f.addDir(kRoot / "models");
    f.addFile(kRoot / "models" / "m.bin", "model");
    f.addDir(fx("profiles") / "xMusic");
    f.addFile(fx("profiles") / "xMusic" / "prefs.json", "{\"ui.theme\":\"dark\"}");
    f.addFile(fx("profiles") / "xMusic" / "history.db", "db");

    // Wipe requested without confirmation is rejected before any deletion.
    UninstallRequest wipeUnconfirmed;
    wipeUnconfirmed.installRoot = kRoot;
    wipeUnconfirmed.wipeUserData = true;
    wipeUnconfirmed.wipeConfirmed = false;
    wipeUnconfirmed.userDataDirs = {fx("profiles") / "xMusic"};
    wipeUnconfirmed.allowedProfileRoots = {fx("profiles")};
    UninstallResult rejected = uninstallRelease(f, wipeUnconfirmed);
    CHECK(!rejected.ok);
    CHECK(rejected.error.find("confirmation") != std::string::npos);
    CHECK(f.has(kRoot / "xMusic.exe"));
    CHECK(f.has(fx("profiles") / "xMusic" / "prefs.json"));

    // Default uninstall preserves user data and unrelated files.
    UninstallRequest normal;
    normal.installRoot = kRoot;
    UninstallResult u = uninstallRelease(f, normal);
    CHECK(u.ok);
    CHECK(!f.has(kRoot / "xMusic.exe"));
    CHECK(!f.has(kRoot / "runtime"));
    CHECK(!f.has(kRoot / "versions"));
    CHECK(!f.has(kRoot / "current.json"));
    CHECK(!u.rootRemoved);
    CHECK_STR(f.text(kRoot / "unrelated.txt"), "keep");
    CHECK_STR(f.text(kRoot / "models" / "m.bin"), "model");
    CHECK_STR(f.text(fx("profiles") / "xMusic" / "prefs.json"), "{\"ui.theme\":\"dark\"}");
    CHECK(f.has(fx("profiles") / "xMusic" / "history.db"));

    // Fresh install with no unrelated files: uninstall removes managed entries and the empty root.
    FakeInstallerFs g;
    makeRelease(g, fx("r1"), "1.0.0", "v1");
    CHECK(installRelease(g, req).ok);
    g.addDir(fx("profiles") / "xMusic-Unified");
    g.addFile(fx("profiles") / "xMusic-Unified" / "prefs.json", "p");
    UninstallRequest wipe;
    wipe.installRoot = kRoot;
    wipe.wipeUserData = true;
    wipe.wipeConfirmed = true;
    wipe.userDataDirs = {fx("profiles") / "xMusic-Unified"};
    wipe.allowedProfileRoots = {fx("profiles")};
    UninstallResult w = uninstallRelease(g, wipe);
    CHECK(w.ok);
    CHECK(w.rootRemoved);
    CHECK(!g.has(kRoot));
    CHECK(!g.has(fx("profiles") / "xMusic-Unified"));
    CHECK_EQ(w.wipedUserData.size(), size_t(1));

    // Wipe target overlapping the install root is rejected without deleting anything.
    FakeInstallerFs h;
    makeRelease(h, fx("r1"), "1.0.0", "v1");
    CHECK(installRelease(h, req).ok);
    UninstallRequest overlap;
    overlap.installRoot = kRoot;
    overlap.wipeUserData = true;
    overlap.wipeConfirmed = true;
    overlap.userDataDirs = {kRoot / "unrelated"};
    overlap.allowedProfileRoots = {fx("profiles")};
    CHECK(!uninstallRelease(h, overlap).ok);
    CHECK(h.has(kRoot / "xMusic.exe"));
    // Relative wipe target rejected.
    UninstallRequest relative;
    relative.installRoot = kRoot;
    relative.wipeUserData = true;
    relative.wipeConfirmed = true;
    relative.userDataDirs = {fs::path("relative/data")};
    relative.allowedProfileRoots = {fx("profiles")};
    CHECK(!uninstallRelease(h, relative).ok);
    CHECK(h.has(kRoot / "xMusic.exe"));
}

void testUninstallLockedAndLinkSafety() {
    FakeInstallerFs f;
    makeRelease(f, fx("r1"), "1.0.0", "v1");
    InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
    CHECK(installRelease(f, req).ok);
    f.lockedSubstring = "runtime/bin/javaw.exe";
    UninstallRequest u;
    u.installRoot = kRoot;
    UninstallResult locked = uninstallRelease(f, u);
    CHECK(!locked.ok);
    CHECK(locked.error.find("locked") != std::string::npos);
    CHECK(f.has(kRoot / "xMusic.exe"));
    CHECK(f.has(kRoot / "runtime" / "bin" / "javaw.exe"));
    CHECK(f.has(kRoot / "current.json"));

    f.lockedSubstring.clear();
    f.addLink(kRoot / "versions" / "1.0.0" / "app" / "evil-link");
    UninstallResult linked = uninstallRelease(f, u);
    CHECK(!linked.ok);
    CHECK(f.has(kRoot / "xMusic.exe"));
    CHECK(f.has(kRoot / "current.json"));
}

void testOwnershipAndStagingCleanupSafety() {
    // Unmarked directories with runtime/ or dot/tmp directories must never be uninstalled.
    {
        FakeInstallerFs f;
        f.addDir(kRoot);
        f.addDir(kRoot / "runtime");
        f.addFile(kRoot / "runtime" / "notes.txt", "keep");
        UninstallRequest req;
        req.installRoot = kRoot;
        UninstallResult r = uninstallRelease(f, req);
        CHECK(!r.ok);
        CHECK(r.error.find("ownership marker") != std::string::npos);
        CHECK_STR(f.text(kRoot / "runtime" / "notes.txt"), "keep");
    }
    {
        FakeInstallerFs f;
        f.addDir(kRoot);
        f.addDir(kRoot / "versions");
        f.addDir(kRoot / "versions" / ".notes");
        f.addFile(kRoot / "versions" / ".notes" / "private.txt", "keep");
        UninstallRequest req;
        req.installRoot = kRoot;
        CHECK(!uninstallRelease(f, req).ok);
        CHECK_STR(f.text(kRoot / "versions" / ".notes" / "private.txt"), "keep");
    }
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        // Corrupt marker refuses uninstall without deleting anything.
        f.addFile(kRoot / INSTALL_MARKER_NAME, "{\"schemaVersion\":1,\"product\":\"xMusic\"}\n");
        UninstallRequest un;
        un.installRoot = kRoot;
        UninstallResult bad = uninstallRelease(f, un);
        CHECK(!bad.ok);
        CHECK(f.has(kRoot / "xMusic.exe"));
        CHECK(f.has(kRoot / "runtime"));
        f.addFile(kRoot / INSTALL_MARKER_NAME, INSTALL_MARKER_CONTENT);

        // Generic dot dirs and *.tmp dirs are preserved; only owned ".<safe>.tmp" staging is removed.
        f.addDir(kRoot / "versions" / ".notes");
        f.addFile(kRoot / "versions" / ".notes" / "private.txt", "keep-dot");
        f.addDir(kRoot / "versions" / "notes.tmp");
        f.addFile(kRoot / "versions" / "notes.tmp" / "private2.txt", "keep-tmp");
        f.addDir(kRoot / "versions" / ".cache.tmp");
        f.addFile(kRoot / "versions" / ".cache.tmp" / "private3.txt", "keep-cache");
        f.addDir(kRoot / "versions" / ".1.0.1.tmp");
        f.addFile(kRoot / "versions" / ".1.0.1.tmp" / "partial", "x");
        UninstallResult u = uninstallRelease(f, un);
        CHECK(u.ok);
        CHECK(!f.has(kRoot / "xMusic.exe"));
        CHECK(!f.has(kRoot / "versions" / ".1.0.1.tmp"));
        CHECK_STR(f.text(kRoot / "versions" / ".notes" / "private.txt"), "keep-dot");
        CHECK_STR(f.text(kRoot / "versions" / "notes.tmp" / "private2.txt"), "keep-tmp");
        CHECK_STR(f.text(kRoot / "versions" / ".cache.tmp" / "private3.txt"), "keep-cache");
        CHECK(!f.has(kRoot / INSTALL_MARKER_NAME));
    }
}

void testWipeTargetsAreConstrained() {
    FakeInstallerFs f;
    makeRelease(f, fx("r1"), "1.0.0", "v1");
    InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
    CHECK(installRelease(f, req).ok);
    const fs::path profiles = fx("profiles");
    const fs::path allowed = profiles / "xMusic-Unified";
    const fs::path outside = fx("elsewhere") / "xMusic-Unified";
    f.addFile(allowed / "prefs.json", "prefs");
    f.addFile(outside / "prefs.json", "outside");
    f.addDir(profiles);
    f.addDir(fx("elsewhere"));
    f.addDir(profiles / "linked", true);
    f.addFile(profiles / "linked" / "xMusic" / "prefs.json", "linked");

    auto wipe = [&](std::vector<fs::path> dirs, std::vector<fs::path> roots) {
        UninstallRequest w;
        w.installRoot = kRoot;
        w.wipeUserData = true;
        w.wipeConfirmed = true;
        w.userDataDirs = std::move(dirs);
        w.allowedProfileRoots = std::move(roots);
        return uninstallRelease(f, w);
    };
    CHECK(!wipe({outside}, {profiles}).ok);
    CHECK_STR(f.text(outside / "prefs.json"), "outside");
    CHECK(!wipe({allowed}, {outside}).ok);
    CHECK(!wipe({fx("elsewhere")}, {fx("elsewhere")}).ok);
    CHECK(!wipe({profiles / "linked" / "xMusic"}, {profiles}).ok);
    CHECK_STR(f.text(profiles / "linked" / "xMusic" / "prefs.json"), "linked");
    CHECK(!wipe({allowed, allowed}, {profiles}).ok);
    CHECK_STR(f.text(allowed / "prefs.json"), "prefs");
    CHECK(f.has(kRoot / "xMusic.exe"));
    // Valid recognized target + explicit allowed root succeeds.
    UninstallResult ok = wipe({allowed}, {profiles});
    CHECK(ok.ok);
    CHECK(!f.has(allowed));
    CHECK_STR(f.text(outside / "prefs.json"), "outside");
}

void testTransactionJournalRecoveryAndRuntimePreservation() {
    struct CrashPoint {
        const char* what;
        bool replace;
        const char* match;
        int skip;
    };
    const CrashPoint points[] = {
        {"version-promoted", false, "1.0.1", 0},
        {"runtime-moved", false, "xmusic-runtime", 0},
        {"runtime-promoted", false, "xmusic-runtime", 1},
        {"root-replaced", true, "xMusic.exe", 0},
        {"state-replaced", true, "current.json", 0},
    };
    for (const CrashPoint& point : points) {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        if (point.replace) {
            f.crashAfterReplaceFor = point.match;
            f.crashReplaceSkip = point.skip;
        } else {
            f.crashAfterRenameFor = point.match;
            f.crashRenameSkip = point.skip;
        }
        bool crashed = false;
        try {
            (void)installRelease(f, req);
        } catch (const SimulatedCrash&) {
            crashed = true;
        }
        CHECK(crashed);
        CHECK(f.has(kRoot / TRANSACTION_JOURNAL_NAME));
        f.crashAfterRenameFor.clear();
        f.crashAfterReplaceFor.clear();
        // Recovery must restore the interrupted transaction even though the next request is invalid/different.
        InstallRequest bad{fx("missing-release"), kRoot, "9.9.9", 200};
        InstallResult r = installRelease(f, bad);
        CHECK(!r.ok);
        CHECK(r.error.find("source image") != std::string::npos);
        assertOldInstallIntact(f);
        CHECK(!f.has(kRoot / TRANSACTION_JOURNAL_NAME));
        CHECK(!f.has(kRoot / "versions" / "1.0.1"));
    }

    // Same-version reinstall: crash after moving the existing version aside restores the old tree.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r1b"), "1.0.0", "v1b");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        req.sourceImage = fx("r1b");
        f.crashAfterRenameFor = "1.0.0";
        f.crashRenameSkip = 0;
        bool crashed = false;
        try {
            (void)installRelease(f, req);
        } catch (const SimulatedCrash&) {
            crashed = true;
        }
        CHECK(crashed);
        CHECK(f.has(kRoot / TRANSACTION_JOURNAL_NAME));
        f.crashAfterRenameFor.clear();
        InstallRequest bad{fx("missing-release"), kRoot, "9.9.9", 200};
        CHECK(!installRelease(f, bad).ok);
        assertOldInstallIntact(f);
        CHECK(!f.has(kRoot / TRANSACTION_JOURNAL_NAME));
    }

    // Failed restoration retains the journal and backups, then a later recovery attempt restores them.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        f.crashAfterRenameFor = "xmusic-runtime";
        f.crashRenameSkip = 0;
        bool crashed = false;
        try {
            (void)installRelease(f, req);
        } catch (const SimulatedCrash&) {
            crashed = true;
        }
        CHECK(crashed);
        f.crashAfterRenameFor.clear();
        CHECK(!f.has(kRoot / "runtime"));
        f.failRenameFor = "xmusic-runtime";  // one-shot failure while restoring runtime backup
        InstallRequest bad{fx("missing-release"), kRoot, "9.9.9", 200};
        InstallResult failed = installRelease(f, bad);
        CHECK(!failed.ok);
        CHECK(failed.error.find("recover") != std::string::npos ||
              failed.error.find("restore") != std::string::npos || failed.error.find("retained") != std::string::npos);
        CHECK(f.has(kRoot / TRANSACTION_JOURNAL_NAME));
        bool backupRetained = false;
        for (const auto& [nodeKey, node] : f.nodes) {
            if (nodeKey.find(".xmusic-runtime.") != std::string::npos &&
                nodeKey.find(".old.tmp") != std::string::npos) {
                backupRetained = true;
            }
        }
        CHECK(backupRetained);
        // Retry: recovery succeeds and removes journal/backups.
        InstallResult retry = installRelease(f, bad);
        CHECK(!retry.ok);
        assertOldInstallIntact(f);
        CHECK(!f.has(kRoot / TRANSACTION_JOURNAL_NAME));
    }

    // Compatible runtime (same manifest runtime digest) is preserved instead of replaced on upgrade.
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1", "same-runtime");
        makeRelease(f, fx("r2"), "1.0.1", "v2", "same-runtime");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        InstallResult up = installRelease(f, req);
        CHECK(up.ok);
        CHECK(up.upgraded);
        CHECK_STR(up.previousVersion, "1.0.0");
        CHECK(up.runtimeKeptCompatible);
        CHECK(!up.runtimeReplaced);
        CHECK_STR(f.text(kRoot / "runtime" / "bin" / "javaw.exe"), "jre-same-runtime");
        CHECK_STR(f.text(kRoot / "xMusic.exe"), "launcher-v2");
        CurrentState st = readState(f);
        CHECK_STR(st.version, "1.0.1");
        CHECK_STR(st.previous, "1.0.0");
        CHECK(st.pending);
    }
}

void testIncompleteReleaseAndLockSafety() {
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        f.erase(fx("r1") / "versions" / "1.0.0" / "app" / "lib" / "a.jar");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        InstallResult r = installRelease(f, req);
        CHECK(!r.ok);
        CHECK(!f.has(kRoot / "current.json"));
        CHECK(!f.has(kRoot / "xMusic.exe"));
    }
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        f.addFile(fx("r1") / "manifest.json", "null");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(!installRelease(f, req).ok);
    }
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        // Corrupting the existing version makes it unusable as a rollback target.
        f.erase(kRoot / "versions" / "1.0.0" / "app" / "lib" / "a.jar");
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        InstallResult up = installRelease(f, req);
        CHECK(up.ok);
        CHECK_STR(up.previousVersion, "");
        CurrentState st = readState(f);
        CHECK_STR(st.version, "1.0.1");
        CHECK_STR(st.previous, "");
        CHECK(!st.pending);
    }
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        CHECK(f.has(kRoot / "versions" / "1.0.0" / "version-manifest.json"));
        // Corrupted previous jar content (not just missing) is caught by the generated version manifest hashes.
        f.addFile(kRoot / "versions" / "1.0.0" / "app" / "lib" / "a.jar", "corrupted");
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        InstallResult up = installRelease(f, req);
        CHECK(up.ok);
        CHECK_STR(up.previousVersion, "");
        CHECK_STR(readState(f).previous, "");
        CHECK(!readState(f).pending);
    }
    {
        FakeInstallerFs f;
        makeRelease(f, fx("r1"), "1.0.0", "v1");
        InstallRequest req{fx("r1"), kRoot, "1.0.0", 100};
        CHECK(installRelease(f, req).ok);
        f.failLock = true;
        UninstallRequest un;
        un.installRoot = kRoot;
        CHECK(!uninstallRelease(f, un).ok);
        CHECK(f.has(kRoot / "xMusic.exe"));
        makeRelease(f, fx("r2"), "1.0.1", "v2");
        req.sourceImage = fx("r2");
        req.version = "1.0.1";
        CHECK(!installRelease(f, req).ok);
        CHECK_STR(readState(f).version, "1.0.0");
    }
    // UTF-8 (Cyrillic) source and install roots keep native paths intact.
    {
        FakeInstallerFs f;
        const fs::path src = fixtureBase() / fs::u8path(u8"релиз-Кириллица");
        const fs::path root = fixtureBase() / fs::u8path(u8"установка-Кириллица");
        makeRelease(f, src, "1.0.0", "v1");
        InstallRequest req{src, root, "1.0.0", 100};
        InstallResult r = installRelease(f, req);
        CHECK(r.ok);
        CHECK_STR(f.text(root / "versions" / "1.0.0" / "app" / "lib" / "a.jar"), "jar-v1");
        UninstallRequest un;
        un.installRoot = root;
        CHECK(uninstallRelease(f, un).ok);
    }
}

void writeRealFile(const fs::path& path, const std::string& data) {
    std::error_code ec;
    fs::create_directories(path.parent_path(), ec);
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    out << data;
}

void writeRealManifest(const fs::path& src, const std::string& version) {
    struct Entry {
        std::string rel;
        std::string sha;
        uint64_t size;
    };
    std::vector<Entry> entries;
    std::error_code ec;
    for (fs::recursive_directory_iterator it(src, ec), end; !ec && it != end; it.increment(ec)) {
        if (!it->is_regular_file()) continue;
        const fs::path relPath = fs::relative(it->path(), src, ec);
        if (ec) break;
        const std::string rel = relPath.generic_u8string();
        if (rel == "manifest.json") continue;
        std::ifstream in(it->path(), std::ios::binary);
        std::string data((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
        entries.push_back({rel, xmusic::sha256Hex(data), static_cast<uint64_t>(data.size())});
    }
    std::sort(entries.begin(), entries.end(), [](const Entry& a, const Entry& b) { return a.rel < b.rel; });
    std::string filesJson;
    std::string appFilesJson;
    const std::string appPrefix = "versions/" + version + "/app/";
    std::string runtimeHashInput;
    std::string launcherSha;
    uint64_t launcherSize = 0;
    std::string uninstallerSha;
    uint64_t uninstallerSize = 0;
    bool hasUninstaller = false;
    for (const Entry& e : entries) {
        const std::string obj = "{\"path\":\"" + e.rel + "\",\"sha256\":\"" + e.sha + "\",\"size\":" +
                                std::to_string(e.size) + "}";
        if (!filesJson.empty()) filesJson += ",";
        filesJson += obj;
        if (e.rel.rfind(appPrefix, 0) == 0) {
            if (!appFilesJson.empty()) appFilesJson += ",";
            appFilesJson += obj;
        }
        if (e.rel.rfind("runtime/", 0) == 0) {
            runtimeHashInput += e.sha + "  " + e.rel.substr(std::string("runtime/").size()) + "\n";
        }
        if (e.rel == "xMusic.exe") {
            launcherSha = e.sha;
            launcherSize = e.size;
        }
        if (e.rel == "Uninstall xMusic.exe") {
            uninstallerSha = e.sha;
            uninstallerSize = e.size;
            hasUninstaller = true;
        }
    }
    std::string manifest = "{\"schemaVersion\":1,\"kind\":\"full\",\"version\":\"" + version + "\",";
    manifest += "\"runtime\":{\"path\":\"runtime\",\"entrypoint\":\"runtime/bin/javaw.exe\",\"sha256\":\"" +
                xmusic::sha256Hex(runtimeHashInput) + "\"},";
    manifest += "\"app\":{\"path\":\"versions/" + version + "/app\",\"argFile\":\"versions/" + version +
                "/app/jvmArgs.txt\",\"files\":[" + appFilesJson + "]},";
    manifest += "\"launcher\":{\"path\":\"xMusic.exe\",\"sha256\":\"" + launcherSha + "\",\"size\":" +
                std::to_string(launcherSize) + "},";
    if (hasUninstaller) {
        manifest += "\"uninstaller\":{\"path\":\"Uninstall xMusic.exe\",\"sha256\":\"" + uninstallerSha +
                    "\",\"size\":" + std::to_string(uninstallerSize) + "},";
    }
    manifest += "\"files\":[" + filesJson + "]}\n";
    writeRealFile(src / "manifest.json", manifest);
}

void makeRealRelease(const fs::path& src, const std::string& version, const std::string& marker) {
    writeRealFile(src / "xMusic.exe", "launcher-" + marker);
    writeRealFile(src / "Uninstall xMusic.exe", "uninstaller-" + marker);
    writeRealFile(src / INSTALL_MARKER_NAME, INSTALL_MARKER_CONTENT);
    writeRealFile(src / "runtime" / "bin" / "javaw.exe", "jre-" + marker);
    writeRealFile(src / "versions" / version / "app" / "lib" / "a.jar", "jar-" + marker);
    writeRealFile(src / "versions" / version / "app" / "jvmArgs.txt", kJvmArgs);
    writeRealFile(src / "versions" / version / "app" / "xcore.dll", "xcore-" + marker);
    writeRealFile(src / "versions" / version / "app" / "win_smtc.dll", "smtc-" + marker);
    writeRealManifest(src, version);
}

void testStdInstallerFsIntegration() {
    std::error_code ec;
    const auto tick = std::chrono::duration_cast<std::chrono::nanoseconds>(
                          std::chrono::high_resolution_clock::now().time_since_epoch())
                          .count();
    const fs::path base = fs::temp_directory_path() / ("xmusic-installer-std-test-" + std::to_string(tick));
    fs::remove_all(base, ec);
    const fs::path release1 = base / fs::u8path(u8"релиз-1");
    const fs::path release2 = base / fs::u8path(u8"релиз-2");
    const fs::path root = base / fs::u8path(u8"установка root");
    const fs::path profilesRoot = base / "profiles";
    const fs::path userData = profilesRoot / "xMusic-Unified";
    makeRealRelease(release1, "1.0.0", "v1");
    makeRealRelease(release2, "1.0.1", "v2");
    writeRealFile(userData / "prefs.json", "prefs");
    writeRealFile(root / "notes.txt", "notes");

    StdInstallerFs realFs;
    InstallRequest req;
    req.sourceImage = release1;
    req.installRoot = root;
    req.version = "1.0.0";
    req.nowSeconds = 500;
    InstallResult first = installRelease(realFs, req);
    CHECK(first.ok);
    CHECK(fs::is_regular_file(root / "runtime" / "bin" / "javaw.exe"));
    CHECK(fs::is_regular_file(root / "versions" / "1.0.0" / "app" / "jvmArgs.txt"));
    CHECK(fs::is_regular_file(root / "current.json"));
    CHECK(fs::is_regular_file(root / "notes.txt"));

    req.sourceImage = release2;
    req.version = "1.0.1";
    InstallResult up = installRelease(realFs, req);
    CHECK(up.ok);
    CHECK(up.upgraded);
    CHECK_STR(up.previousVersion, "1.0.0");
    std::string currentText;
    std::string readError;
    CHECK(realFs.readFileCapped(root / "current.json", MAX_CURRENT_JSON_BYTES, currentText, readError));
    CurrentState st;
    std::string parseError;
    CHECK(parseCurrentJson(currentText, st, parseError));
    CHECK_STR(st.version, "1.0.1");
    CHECK_STR(st.previous, "1.0.0");
    CHECK(st.pending);
    CHECK(fs::is_regular_file(root / "versions" / "1.0.0" / "app" / "lib" / "a.jar"));

    // Source with a symlink is rejected; creation failure is checked explicitly instead of assumed.
    const fs::path linkedRelease = base / "release-link";
    makeRealRelease(linkedRelease, "1.0.2", "v3");
    const fs::path outsideSecret = base / "outside-secret.txt";
    writeRealFile(outsideSecret, "secret");
    std::error_code linkEc;
    fs::create_symlink(outsideSecret, linkedRelease / "versions" / "1.0.2" / "app" / "link", linkEc);
    if (!linkEc) {
        InstallRequest bad;
        bad.sourceImage = linkedRelease;
        bad.installRoot = root;
        bad.version = "1.0.2";
        CHECK(!installRelease(realFs, bad).ok);
        CHECK(fs::exists(outsideSecret));
    } else {
        // Symlink privilege unavailable on this host: honestly skip symbolic-link assertion.
        std::cout << "note: symlink creation unavailable (" << linkEc.message() << "); skipping symlink case\n";
    }

    // Unmarked real directory refuses uninstall without creating a lock file or deleting data.
    const fs::path unmarked = base / "unmarked";
    writeRealFile(unmarked / "runtime" / "notes.txt", "keep");
    UninstallRequest unmarkedReq;
    unmarkedReq.installRoot = unmarked;
    UninstallResult unmarkedResult = uninstallRelease(realFs, unmarkedReq);
    CHECK(!unmarkedResult.ok);
    CHECK(!fs::exists(unmarked / INSTALL_LOCK_NAME));
    CHECK(fs::exists(unmarked / "runtime" / "notes.txt"));

    UninstallRequest wipe;
    wipe.installRoot = root;
    wipe.wipeUserData = true;
    wipe.wipeConfirmed = true;
    wipe.userDataDirs = {userData};
    wipe.allowedProfileRoots = {profilesRoot};
    UninstallResult un = uninstallRelease(realFs, wipe);
    CHECK(un.ok);
    CHECK(fs::exists(root / "notes.txt"));
    CHECK(!fs::exists(root / "xMusic.exe"));
    CHECK(!fs::exists(root / "versions"));
    CHECK(!fs::exists(userData));
    fs::remove_all(base, ec);
}

}  // namespace

int main() {
    testFreshInstallPreservesUnrelatedFiles();
    testRepeatedUpgradesAndPruning();
    testInvalidVersionsAndSourcesRejected();
    testInterruptedInstallCleansStaleStaging();
    testRecoverInterruptedCommitState();
    testLockedFileDetection();
    testFailedActivationRollsBack();
    testUninstallPreservesByDefaultAndWipeRequiresConsent();
    testUninstallLockedAndLinkSafety();
    testStdInstallerFsIntegration();
    testOwnershipAndStagingCleanupSafety();
    testWipeTargetsAreConstrained();
    testTransactionJournalRecoveryAndRuntimePreservation();
    testIncompleteReleaseAndLockSafety();

    std::cout << "installer_tests: " << (g_checks - g_failures) << "/" << g_checks << " checks passed"
              << (g_failures == 0 ? "\n" : ", " + std::to_string(g_failures) + " FAILED\n");
    return g_failures == 0 ? 0 : 1;
}
