#include "installer_core.h"

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <map>
#include <memory>
#include <thread>
#include <system_error>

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

#include "launcher_core.h"
#include "release_manifest.h"
#include "sha256.h"

namespace xmusic::installer {

namespace {

namespace fs = std::filesystem;

bool isAsciiDigitChar(char c) { return c >= '0' && c <= '9'; }

uint64_t nextNonce() {
    static std::atomic<uint64_t> counter{0};
    uint64_t tick = static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch())
            .count());
    return (tick << 16) ^ (++counter);
}

fs::path childPath(const fs::path& parent, const std::string& utf8Name) { return parent / fs::u8path(utf8Name); }

std::string lowerAscii(std::string value) {
    std::transform(value.begin(), value.end(), value.begin(),
                   [](unsigned char c) { return static_cast<char>(c >= 'A' && c <= 'Z' ? c - 'A' + 'a' : c); });
    return value;
}

// Windows path identity is case-insensitive; use lowercase keys for retention/overlap decisions consistently.
std::string versionIdentity(const std::string& version) { return lowerAscii(version); }

int compareVersionNames(const std::string& a, const std::string& b) {
    size_t ia = 0;
    size_t ib = 0;
    while (ia < a.size() && ib < b.size()) {
        bool da = isAsciiDigitChar(a[ia]);
        bool db = isAsciiDigitChar(b[ib]);
        if (da && db) {
            size_t ea = ia;
            while (ea < a.size() && isAsciiDigitChar(a[ea])) ++ea;
            size_t eb = ib;
            while (eb < b.size() && isAsciiDigitChar(b[eb])) ++eb;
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
            char ca = a[ia];
            char cb = b[ib];
            if (ca >= 'A' && ca <= 'Z') ca = static_cast<char>(ca - 'A' + 'a');
            if (cb >= 'A' && cb <= 'Z') cb = static_cast<char>(cb - 'A' + 'a');
            if (ca != cb) return ca < cb ? -1 : 1;
            ++ia;
            ++ib;
        }
    }
    if (ia < a.size()) return 1;
    if (ib < b.size()) return -1;
    return 0;
}

std::string normalizeKey(const fs::path& path) {
    std::string key = path.lexically_normal().generic_u8string();
    while (key.size() > 1 && (key.back() == '/' || key.back() == '\\')) key.pop_back();
    return lowerAscii(key);
}

bool isSameOrDescendant(const fs::path& candidate, const fs::path& tree) {
    const std::string c = normalizeKey(candidate);
    const std::string t = normalizeKey(tree);
    if (c == t) return true;
    return c.size() > t.size() && c.compare(0, t.size(), t) == 0 &&
           (c[t.size()] == '/' || c[t.size()] == '\\');
}

bool isStrictDescendant(const fs::path& candidate, const fs::path& tree) {
    return normalizeKey(candidate) != normalizeKey(tree) && isSameOrDescendant(candidate, tree);
}

bool removeOwnedTemp(InstallerFs& fs, const fs::path& path, std::string& error) {
    if (!fs.exists(path)) return true;
    if (fs.isLink(path)) {
        error = "refusing to touch link/reparse point at " + path.u8string();
        return false;
    }
    if (!fs.removeTree(path, error)) return false;
    return true;
}

bool validatePlainTree(InstallerFs& fs, const fs::path& path, std::string& error) {
    if (fs.isLink(path)) {
        error = "link/reparse point is not allowed: " + path.u8string();
        return false;
    }
    if (fs.isRegularFile(path)) return true;
    if (!fs.isDirectory(path)) {
        error = "unsupported filesystem entry: " + path.u8string();
        return false;
    }
    std::vector<std::string> names;
    if (!fs.listDirectory(path, names, error)) return false;
    for (const std::string& name : names) {
        if (!validatePlainTree(fs, childPath(path, name), error)) return false;
    }
    return true;
}

bool collectRelativeFiles(InstallerFs& fs, const fs::path& current, const std::string& prefix,
                          std::vector<std::string>& files, std::string& error, size_t& visited) {
    if (++visited > 100000) {
        error = "tree contains too many entries";
        return false;
    }
    std::vector<std::string> names;
    if (!fs.listDirectory(current, names, error)) return false;
    std::sort(names.begin(), names.end());
    for (const std::string& name : names) {
        const fs::path child = childPath(current, name);
        if (fs.isLink(child)) {
            error = "link/reparse point not allowed: " + child.u8string();
            return false;
        }
        const std::string rel = prefix.empty() ? name : prefix + "/" + name;
        if (fs.isDirectory(child)) {
            if (!collectRelativeFiles(fs, child, rel, files, error, visited)) return false;
        } else if (fs.isRegularFile(child)) {
            files.push_back(rel);
        } else {
            error = "unsupported filesystem entry: " + child.u8string();
            return false;
        }
    }
    return true;
}

bool scanTreeForLinksAndLocks(InstallerFs& fs, const fs::path& path, bool& linkFound, fs::path& lockedPath,
                              std::string& error) {
    linkFound = false;
    if (!fs.exists(path)) return true;
    if (fs.isLink(path)) {
        linkFound = true;
        error = "link/reparse point at " + path.u8string();
        return true;
    }
    if (fs.isRegularFile(path)) {
        std::string lockError;
        if (fs.isLocked(path, lockError)) {
            lockedPath = path;
            return true;
        }
        if (!lockError.empty()) {
            error = "lock probe failed for " + path.u8string() + ": " + lockError;
            return false;
        }
        return true;
    }
    if (!fs.isDirectory(path)) {
        error = "unsupported filesystem entry: " + path.u8string();
        return false;
    }
    std::vector<std::string> names;
    if (!fs.listDirectory(path, names, error)) return false;
    for (const std::string& name : names) {
        if (!scanTreeForLinksAndLocks(fs, childPath(path, name), linkFound, lockedPath, error)) return false;
        if (linkFound || !lockedPath.empty()) return true;
    }
    return true;
}

bool checkNoLinksOrLocks(InstallerFs& fs, const fs::path& path, const std::string& label, std::string& error) {
    bool linkFound = false;
    fs::path locked;
    std::string scanError;
    if (!scanTreeForLinksAndLocks(fs, path, linkFound, locked, scanError)) {
        error = scanError;
        return false;
    }
    if (linkFound) {
        error = label + " contains a link/reparse point: " + scanError;
        return false;
    }
    if (!locked.empty()) {
        error = label + " is in use (locked): " + locked.u8string();
        return false;
    }
    return true;
}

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

std::string unquoteWhole(const std::string& value) {
    if (value.size() >= 2 && value.front() == '"' && value.back() == '"') {
        return value.substr(1, value.size() - 2);
    }
    return value;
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
        const std::string value = unquoteWhole(raw);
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
        const std::string option = unquoteWhole(line);
        if (expectingClasspath) {
            if (!addClasspath(option)) return false;
            expectingClasspath = false;
            continue;
        }
        if (option == "-cp" || option == "-classpath") {
            expectingClasspath = true;
            continue;
        }
        if (option.compare(0, 4, "-cp=") == 0) {
            if (!addClasspath(option.substr(4))) return false;
            continue;
        }
        if (option.compare(0, 11, "-classpath=") == 0) {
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

bool validateAppStructure(InstallerFs& fs, const fs::path& appDir, std::string& reason) {
    const fs::path argFile = appDir / "jvmArgs.txt";
    if (!fs.isRegularFile(argFile)) {
        reason = "app jvmArgs.txt is missing or not plain";
        return false;
    }
    std::string content;
    std::string readError;
    if (!fs.readFileCapped(argFile, launcher::MAX_JVM_ARGS_BYTES, content, readError)) {
        reason = "app jvmArgs.txt is unreadable: " + readError;
        return false;
    }
    std::string argsError;
    if (!launcher::validateJvmArgsText(content, argsError)) {
        reason = "app jvmArgs.txt is invalid: " + argsError;
        return false;
    }
    JvmArgsStructure structure;
    if (!parseJvmArgsStructure(content, structure, argsError)) {
        reason = "app jvmArgs.txt structure is invalid: " + argsError;
        return false;
    }
    if (!structure.hasMainEntry) {
        reason = "app jvmArgs.txt has no MainKt entry point";
        return false;
    }
    for (const std::string& entry : structure.classpathEntries) {
        const fs::path entryPath = childPath(appDir, entry);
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
    return true;
}

bool computeTreeHash(InstallerFs& fs, const fs::path& root, const std::vector<std::string>& relFiles,
                     std::string& outHash, std::string& error) {
    std::vector<std::string> sorted = relFiles;
    std::sort(sorted.begin(), sorted.end());
    std::string manifestText;
    for (const std::string& rel : sorted) {
        std::string hash;
        uint64_t size = 0;
        if (!fs.hashFileSha256(childPath(root, rel), 1024ull * 1024ull * 1024ull, hash, size, error)) return false;
        manifestText += hash + "  " + rel + "\n";
    }
    outHash = xmusic::sha256Hex(manifestText);
    return true;
}

bool validateManifestInventory(InstallerFs& fs, const fs::path& imageRoot,
                               const manifest::ReleaseManifest& manifestValue, const std::string& version,
                               std::string& error) {
    if (!manifest::validateManifestAppEntries(manifestValue, version, error)) return false;
    const fs::path sourceVersionDir = imageRoot / "versions" / fs::u8path(version);
    const fs::path sourceApp = sourceVersionDir / "app";
    std::vector<std::string> appFilesRel;
    std::string walkError;
    size_t visited = 0;
    if (!collectRelativeFiles(fs, sourceApp, "", appFilesRel, walkError, visited)) {
        error = walkError;
        return false;
    }
    const std::string appPrefix = "versions/" + version + "/app/";
    std::map<std::string, manifest::FileEntry> expectedApp;
    for (const manifest::FileEntry& entry : manifestValue.appFiles) {
        const std::string rel = entry.path.substr(appPrefix.size());
        expectedApp[rel] = entry;
        const fs::path actual = childPath(sourceApp, rel);
        if (!fs.isRegularFile(actual)) {
            error = "source app file is missing: " + entry.path;
            return false;
        }
        std::string hash;
        uint64_t size = 0;
        if (!fs.hashFileSha256(actual, 1024ull * 1024ull * 1024ull, hash, size, error)) return false;
        if (size != entry.size || hash != entry.sha256) {
            error = "source app file hash/size mismatch: " + entry.path;
            return false;
        }
    }
    if (appFilesRel.size() != expectedApp.size()) {
        error = "source app inventory does not match manifest.app.files";
        return false;
    }
    for (const std::string& rel : appFilesRel) {
        if (expectedApp.find(rel) == expectedApp.end()) {
            error = "source app contains unlisted file: " + rel;
            return false;
        }
    }

    std::vector<std::string> allRel;
    visited = 0;
    if (!collectRelativeFiles(fs, imageRoot, "", allRel, walkError, visited)) {
        error = walkError;
        return false;
    }
    std::map<std::string, manifest::FileEntry> expectedAll;
    for (const manifest::FileEntry& entry : manifestValue.files) {
        expectedAll[lowerAscii(entry.path)] = entry;
        const fs::path actual = childPath(imageRoot, entry.path);
        if (!fs.isRegularFile(actual)) {
            error = "source manifest file is missing: " + entry.path;
            return false;
        }
        std::string hash;
        uint64_t size = 0;
        if (!fs.hashFileSha256(actual, 1024ull * 1024ull * 1024ull, hash, size, error)) return false;
        if (size != entry.size || hash != entry.sha256) {
            error = "source manifest hash/size mismatch: " + entry.path;
            return false;
        }
    }
    for (const std::string& rel : allRel) {
        if (lowerAscii(rel) == "manifest.json") continue;
        if (expectedAll.find(lowerAscii(rel)) == expectedAll.end()) {
            error = "source image contains file not listed in manifest.files: " + rel;
            return false;
        }
    }
    if (expectedAll.size() + 1 != allRel.size()) {
        // One manifest.json exists but is not self-listed; any other mismatch is already reported above.
        bool hasManifest = false;
        for (const std::string& rel : allRel) {
            if (lowerAscii(rel) == "manifest.json") hasManifest = true;
        }
        if (!hasManifest || expectedAll.size() + 1 != allRel.size()) {
            error = "source manifest inventory does not match files on disk";
            return false;
        }
    }
    // Launcher/uninstaller/icon metadata consistency.
    auto entryByPath = [&](const std::string& path) -> const manifest::FileEntry* {
        auto it = expectedAll.find(lowerAscii(path));
        return it == expectedAll.end() ? nullptr : &it->second;
    };
    const manifest::FileEntry* launcherEntry = entryByPath("xMusic.exe");
    if (!launcherEntry || launcherEntry->sha256 != manifestValue.launcherSha256 ||
        launcherEntry->size != manifestValue.launcherSize) {
        error = "manifest launcher entry does not match files inventory";
        return false;
    }
    if (manifestValue.hasUninstaller) {
        const manifest::FileEntry* un = entryByPath("Uninstall xMusic.exe");
        if (!un || un->sha256 != manifestValue.uninstallerSha256 || un->size != manifestValue.uninstallerSize) {
            error = "manifest uninstaller entry does not match files inventory";
            return false;
        }
    }
    if (manifestValue.hasIcon) {
        const manifest::FileEntry* icon = entryByPath("xmusic.ico");
        if (!icon || icon->sha256 != manifestValue.iconSha256 || icon->size != manifestValue.iconSize) {
            error = "manifest icon entry does not match files inventory";
            return false;
        }
    }
    // Runtime tree hash.
    std::vector<std::string> runtimeRel;
    const std::string runtimePrefix = "runtime/";
    for (const std::string& rel : allRel) {
        if (rel.compare(0, runtimePrefix.size(), runtimePrefix) == 0) {
            runtimeRel.push_back(rel.substr(runtimePrefix.size()));
        }
    }
    if (runtimeRel.empty()) {
        error = "source runtime contains no files";
        return false;
    }
    std::string runtimeHash;
    if (!computeTreeHash(fs, imageRoot / "runtime", runtimeRel, runtimeHash, error)) return false;
    if (runtimeHash != manifestValue.runtimeSha256) {
        error = "source runtime tree hash does not match manifest.runtime.sha256";
        return false;
    }
    return true;
}

bool validateVersionManifestAt(InstallerFs& fs, const fs::path& versionDir, const fs::path& appDir,
                                const std::string& version, std::string& error) {
    const fs::path manifestPath = versionDir / "version-manifest.json";
    if (!fs.exists(manifestPath)) return true;
    if (fs.isLink(manifestPath) || !fs.isRegularFile(manifestPath)) {
        error = "version-manifest.json is not a plain regular file";
        return false;
    }
    std::string raw;
    if (!fs.readFileCapped(manifestPath, launcher::MAX_MANIFEST_BYTES, raw, error)) {
        error = "cannot read version-manifest.json: " + error;
        return false;
    }
    manifest::VersionManifest parsed;
    std::string parseError;
    if (!manifest::parseVersionManifest(raw, parsed, parseError)) {
        error = "version-manifest.json is invalid: " + parseError;
        return false;
    }
    if (parsed.version != version) {
        error = "version-manifest.json version does not match";
        return false;
    }
    std::map<std::string, manifest::FileEntry> expected;
    for (const manifest::FileEntry& entry : parsed.files) expected[entry.path] = entry;
    std::vector<std::string> actualFiles;
    std::string walkError;
    size_t visited = 0;
    if (!collectRelativeFiles(fs, appDir, "", actualFiles, walkError, visited)) {
        error = walkError;
        return false;
    }
    if (actualFiles.size() != expected.size()) {
        error = "version-manifest.json inventory does not match app files";
        return false;
    }
    for (const std::string& rel : actualFiles) {
        auto it = expected.find(rel);
        if (it == expected.end()) {
            error = "version-manifest.json is missing app file: " + rel;
            return false;
        }
        const fs::path actual = childPath(appDir, rel);
        std::string hash;
        uint64_t size = 0;
        if (!fs.hashFileSha256(actual, 1024ull * 1024ull * 1024ull, hash, size, walkError)) {
            error = "cannot hash app file: " + walkError;
            return false;
        }
        if (size != it->second.size || hash != it->second.sha256) {
            error = "version-manifest.json hash/size mismatch for " + rel;
            return false;
        }
    }
    return true;
}

bool validateReleaseSource(InstallerFs& fs, const fs::path& source, const std::string& version,
                           manifest::ReleaseManifest& outManifest, std::string& error) {
    if (!fs.isDirectory(source)) {
        error = "source image is not a plain directory";
        return false;
    }
    if (!fs.isRegularFile(source / "xMusic.exe")) {
        error = "source image is missing a plain xMusic.exe";
        return false;
    }
    if (!fs.isDirectory(source / "runtime") || !fs.isDirectory(source / "runtime" / "bin") ||
        !fs.isRegularFile(source / "runtime" / "bin" / "javaw.exe")) {
        error = "source image runtime/bin/javaw.exe is missing or not plain";
        return false;
    }
    const fs::path sourceVersionDir = source / "versions" / fs::u8path(version);
    const fs::path sourceApp = sourceVersionDir / "app";
    if (!fs.isDirectory(sourceVersionDir) || !fs.isDirectory(sourceApp)) {
        error = "source image is missing versions/" + version + "/app";
        return false;
    }
    if (fs.exists(source / launcher::INSTALL_MARKER_NAME)) {
        std::string marker;
        std::string readError;
        if (!fs.isRegularFile(source / launcher::INSTALL_MARKER_NAME) ||
            !fs.readFileCapped(source / launcher::INSTALL_MARKER_NAME, 4096, marker, readError) ||
            marker != launcher::INSTALL_MARKER_CONTENT) {
            error = "source image installation marker is invalid";
            return false;
        }
    }
    if (!fs.isRegularFile(source / "manifest.json")) {
        error = "source image is missing a plain manifest.json";
        return false;
    }
    std::string manifestRaw;
    std::string readError;
    if (!fs.readFileCapped(source / "manifest.json", launcher::MAX_MANIFEST_BYTES, manifestRaw, readError)) {
        error = "source manifest.json is unreadable: " + readError;
        return false;
    }
    std::string manifestError;
    if (!manifest::parseReleaseManifest(manifestRaw, outManifest, manifestError)) {
        error = "source manifest.json is invalid: " + manifestError;
        return false;
    }
    if (outManifest.version != version) {
        error = "source manifest version does not match requested version";
        return false;
    }
    if (!validatePlainTree(fs, source / "runtime", error)) {
        error = "source runtime is invalid: " + error;
        return false;
    }
    if (!validatePlainTree(fs, sourceVersionDir, error)) {
        error = "source version is invalid: " + error;
        return false;
    }
    static const char* kManagedFiles[] = {"xMusic.exe", "manifest.json", "xmusic.ico", "Uninstall xMusic.exe",
                                          launcher::INSTALL_MARKER_NAME};
    for (const char* name : kManagedFiles) {
        const fs::path path = source / name;
        if (!fs.exists(path)) continue;
        if (fs.isLink(path) || !fs.isRegularFile(path)) {
            error = std::string("source image file is not a plain regular file: ") + name;
            return false;
        }
    }
    if (!validateAppStructure(fs, sourceApp, error)) return false;
    if (!validateVersionManifestAt(fs, sourceVersionDir, sourceApp, version, error)) return false;
    if (!validateManifestInventory(fs, source, outManifest, version, error)) return false;
    return true;
}

// ---------------------------------------------------------------------------------------------------------
// Transaction journal (line-oriented, all values hex-encoded where arbitrary text is possible)
// ---------------------------------------------------------------------------------------------------------

struct Journal {
    std::string txId;
    std::string version;
    std::string previous;
    std::string phase;  // prepared, version, runtime, files, activated
    bool hadVersion = false;
    bool hadRuntime = false;
    bool hadCurrent = false;
    std::string oldCurrent;
    bool runtimeKeep = false;
    std::vector<std::string> rootFiles;
    std::vector<bool> rootHadTarget;
};

std::string hexEncode(const std::string& value) {
    static const char* kHex = "0123456789abcdef";
    std::string out;
    out.reserve(value.size() * 2);
    for (unsigned char c : value) {
        out.push_back(kHex[c >> 4]);
        out.push_back(kHex[c & 0xF]);
    }
    return out;
}

bool hexDecode(const std::string& value, std::string& out) {
    if (value.size() % 2 != 0) return false;
    auto nibble = [](char c) -> int {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    };
    out.clear();
    out.reserve(value.size() / 2);
    for (size_t i = 0; i < value.size(); i += 2) {
        int hi = nibble(value[i]);
        int lo = nibble(value[i + 1]);
        if (hi < 0 || lo < 0) return false;
        out.push_back(static_cast<char>((hi << 4) | lo));
    }
    return true;
}

bool isSafeTxId(const std::string& id) {
    if (id.empty() || id.size() > 96) return false;
    for (unsigned char c : id) {
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-')) return false;
    }
    return true;
}

fs::path journalPath(const fs::path& root) { return root / TRANSACTION_JOURNAL_NAME; }
fs::path versionStagePath(const fs::path& root, const std::string& version, const std::string& tx) {
    return root / "versions" / fs::u8path("." + version + "." + tx + ".tmp");
}
fs::path versionOldPath(const fs::path& root, const std::string& version, const std::string& tx) {
    return root / "versions" / fs::u8path("." + version + "." + tx + ".old.tmp");
}
fs::path runtimeStagePath(const fs::path& root, const std::string& tx) {
    return root / fs::u8path(".xmusic-runtime." + tx + ".new.tmp");
}
fs::path runtimeOldPath(const fs::path& root, const std::string& tx) {
    return root / fs::u8path(".xmusic-runtime." + tx + ".old.tmp");
}
fs::path rootStagePath(const fs::path& root, const std::string& name, const std::string& tx) {
    return root / fs::u8path("." + name + "." + tx + ".new.tmp");
}
fs::path rootBackupPath(const fs::path& root, const std::string& name, const std::string& tx) {
    return root / fs::u8path("." + name + "." + tx + ".old.tmp");
}
fs::path stateTempPath(const fs::path& root, const std::string& tx) {
    return root / fs::u8path(".current.json." + tx + ".new.tmp");
}
fs::path journalTempPath(const fs::path& root, const std::string& tx) {
    return root / fs::u8path(".xmusic-transaction." + tx + ".new.tmp");
}

std::string serializeJournal(const Journal& journal) {
    std::string out = "xmusic-transaction-v1\n";
    out += "tx=" + journal.txId + "\n";
    out += "version=" + hexEncode(journal.version) + "\n";
    out += "previous=" + hexEncode(journal.previous) + "\n";
    out += "phase=" + journal.phase + "\n";
    out += std::string("hadVersion=") + (journal.hadVersion ? "1" : "0") + "\n";
    out += std::string("hadRuntime=") + (journal.hadRuntime ? "1" : "0") + "\n";
    out += std::string("hadCurrent=") + (journal.hadCurrent ? "1" : "0") + "\n";
    out += std::string("runtimeKeep=") + (journal.runtimeKeep ? "1" : "0") + "\n";
    out += "oldCurrent=" + hexEncode(journal.oldCurrent) + "\n";
    for (size_t i = 0; i < journal.rootFiles.size(); ++i) {
        out += "root=" + hexEncode(journal.rootFiles[i]) + ":" +
               ((i < journal.rootHadTarget.size() && journal.rootHadTarget[i]) ? "1" : "0") + "\n";
    }
    return out;
}

bool parseJournal(const std::string& text, Journal& out, std::string& error) {
    out = Journal{};
    std::vector<std::string> lines;
    size_t start = 0;
    for (size_t i = 0; i <= text.size(); ++i) {
        if (i == text.size() || text[i] == '\n') {
            lines.push_back(text.substr(start, i - start));
            start = i + 1;
        }
    }
    if (lines.empty() || lines[0] != "xmusic-transaction-v1") {
        error = "unsupported transaction journal format";
        return false;
    }
    static const char* kAllowedFiles[] = {"xMusic.exe", "manifest.json", "xmusic.ico", "Uninstall xMusic.exe",
                                          launcher::INSTALL_MARKER_NAME};
    for (size_t i = 1; i < lines.size(); ++i) {
        const std::string& line = lines[i];
        if (line.empty()) continue;
        const size_t eq = line.find('=');
        if (eq == std::string::npos) {
            error = "malformed journal line";
            return false;
        }
        const std::string key = line.substr(0, eq);
        const std::string value = line.substr(eq + 1);
        if (key == "tx") {
            out.txId = value;
        } else if (key == "version") {
            if (!hexDecode(value, out.version)) return false;
        } else if (key == "previous") {
            if (!hexDecode(value, out.previous)) return false;
        } else if (key == "phase") {
            out.phase = value;
        } else if (key == "hadVersion") {
            out.hadVersion = value == "1";
        } else if (key == "hadRuntime") {
            out.hadRuntime = value == "1";
        } else if (key == "hadCurrent") {
            out.hadCurrent = value == "1";
        } else if (key == "runtimeKeep") {
            out.runtimeKeep = value == "1";
        } else if (key == "oldCurrent") {
            if (!hexDecode(value, out.oldCurrent) || out.oldCurrent.size() > launcher::MAX_CURRENT_JSON_BYTES) {
                error = "invalid oldCurrent in journal";
                return false;
            }
        } else if (key == "root") {
            const size_t colon = value.find(':');
            if (colon == std::string::npos) {
                error = "malformed root entry in journal";
                return false;
            }
            std::string name;
            if (!hexDecode(value.substr(0, colon), name)) return false;
            bool allowed = false;
            for (const char* allowedName : kAllowedFiles) {
                if (name == allowedName) allowed = true;
            }
            if (!allowed) {
                error = "unexpected root file in journal";
                return false;
            }
            out.rootFiles.push_back(name);
            out.rootHadTarget.push_back(value.substr(colon + 1) == "1");
        } else {
            error = "unknown journal field: " + key;
            return false;
        }
    }
    if (!isSafeTxId(out.txId)) {
        error = "invalid transaction id";
        return false;
    }
    if (!launcher::isSafeVersionName(out.version)) {
        error = "invalid transaction version";
        return false;
    }
    if (!out.previous.empty() && !launcher::isSafeVersionName(out.previous)) {
        error = "invalid transaction previous version";
        return false;
    }
    if (out.phase != "prepared" && out.phase != "version" && out.phase != "runtime" && out.phase != "files" &&
        out.phase != "activated") {
        error = "invalid transaction phase";
        return false;
    }
    if (out.rootFiles.size() != out.rootHadTarget.size()) {
        error = "root file list mismatch in journal";
        return false;
    }
    return true;
}

bool saveJournal(InstallerFs& fs, const fs::path& root, const Journal& journal, std::string& error) {
    const std::string data = serializeJournal(journal);
    const fs::path target = journalPath(root);
    const fs::path tmp = journalTempPath(root, journal.txId);
    if (fs.exists(tmp)) {
        if (!removeOwnedTemp(fs, tmp, error)) return false;
    }
    if (!fs.writeFileExclusive(tmp, data, error)) return false;
    if (!fs.replaceFile(tmp, target, error)) {
        std::string ignored;
        fs.removeTree(tmp, ignored);
        return false;
    }
    return true;
}

bool loadJournal(InstallerFs& fs, const fs::path& root, Journal& out, bool& present, std::string& error) {
    present = false;
    const fs::path path = journalPath(root);
    if (!fs.exists(path)) return true;
    if (fs.isLink(path) || !fs.isRegularFile(path)) {
        error = "transaction journal is not a plain regular file";
        return false;
    }
    std::string raw;
    if (!fs.readFileCapped(path, 1024 * 1024, raw, error)) {
        error = "cannot read transaction journal: " + error;
        return false;
    }
    if (!parseJournal(raw, out, error)) {
        error = "invalid transaction journal: " + error;
        return false;
    }
    present = true;
    return true;
}

bool cleanupJournalPaths(InstallerFs& fs, const fs::path& root, const Journal& journal, std::string& error) {
    std::vector<fs::path> paths;
    paths.push_back(versionStagePath(root, journal.version, journal.txId));
    paths.push_back(versionOldPath(root, journal.version, journal.txId));
    paths.push_back(runtimeStagePath(root, journal.txId));
    paths.push_back(runtimeOldPath(root, journal.txId));
    paths.push_back(stateTempPath(root, journal.txId));
    paths.push_back(journalTempPath(root, journal.txId));
    for (const std::string& name : journal.rootFiles) {
        paths.push_back(rootStagePath(root, name, journal.txId));
        paths.push_back(rootBackupPath(root, name, journal.txId));
    }
    for (const fs::path& path : paths) {
        if (!fs.exists(path)) continue;
        if (fs.isLink(path)) {
            error = "refusing to remove link/reparse point at " + path.u8string();
            return false;
        }
        if (!fs.removeTree(path, error)) return false;
    }
    return true;
}

bool restoreOldCurrent(InstallerFs& fs, const fs::path& root, const Journal& journal, std::string& error) {
    const fs::path currentPath = root / "current.json";
    if (journal.hadCurrent) {
        const fs::path tmp = stateTempPath(root, journal.txId);
        if (fs.exists(tmp)) {
            if (!removeOwnedTemp(fs, tmp, error)) return false;
        }
        if (!fs.writeFileExclusive(tmp, journal.oldCurrent, error)) return false;
        if (!fs.replaceFile(tmp, currentPath, error)) {
            std::string ignored;
            fs.removeTree(tmp, ignored);
            return false;
        }
        return true;
    }
    if (fs.exists(currentPath)) {
        if (fs.isLink(currentPath) || !fs.isRegularFile(currentPath)) {
            error = "current.json is not a plain regular file during recovery";
            return false;
        }
        if (!fs.removeTree(currentPath, error)) return false;
    }
    return true;
}

// Roll back a non-activated transaction. Returns false (retaining journal + backups) when restoration fails.
bool rollbackJournal(InstallerFs& fs, const fs::path& root, const Journal& journal, std::string& error) {
    bool ok = true;
    std::string stepError;
    const fs::path versionDir = root / "versions" / fs::u8path(journal.version);
    const fs::path appStage = versionStagePath(root, journal.version, journal.txId);
    const fs::path appOld = versionOldPath(root, journal.version, journal.txId);
    const fs::path runtimeDir = root / "runtime";
    const fs::path runtimeStage = runtimeStagePath(root, journal.txId);
    const fs::path runtimeOld = runtimeOldPath(root, journal.txId);

    if (journal.phase == "version" || journal.phase == "runtime" || journal.phase == "files") {
        if (journal.hadVersion) {
            if (fs.exists(appOld)) {
                if (fs.exists(versionDir) && !removeOwnedTemp(fs, versionDir, stepError)) {
                    ok = false;
                    error = "cannot remove promoted version during recovery: " + stepError;
                } else if (!fs.exists(versionDir) && !fs.renamePath(appOld, versionDir, stepError)) {
                    ok = false;
                    error = "cannot restore version backup: " + stepError;
                }
            } else if (!fs.exists(versionDir)) {
                ok = false;
                error = "version backup is missing during recovery; backups retained";
            }
        } else {
            if (fs.exists(versionDir) && !removeOwnedTemp(fs, versionDir, stepError)) {
                ok = false;
                error = "cannot remove newly promoted version during recovery: " + stepError;
            }
        }
    }
    if (!journal.runtimeKeep && (journal.phase == "runtime" || journal.phase == "files")) {
        if (journal.hadRuntime) {
            if (fs.exists(runtimeOld)) {
                if (fs.exists(runtimeDir) && !removeOwnedTemp(fs, runtimeDir, stepError)) {
                    ok = false;
                    error = "cannot remove promoted runtime during recovery: " + stepError;
                } else if (!fs.exists(runtimeDir) && !fs.renamePath(runtimeOld, runtimeDir, stepError)) {
                    ok = false;
                    error = "cannot restore runtime backup: " + stepError;
                }
            } else if (!fs.exists(runtimeDir)) {
                ok = false;
                error = "runtime backup is missing during recovery; backups retained";
            }
        } else {
            if (fs.exists(runtimeDir) && !removeOwnedTemp(fs, runtimeDir, stepError)) {
                ok = false;
                error = "cannot remove newly promoted runtime during recovery: " + stepError;
            }
        }
    }
    if (journal.phase == "files") {
        for (auto it = journal.rootFiles.rbegin(); it != journal.rootFiles.rend(); ++it) {
            size_t index = static_cast<size_t>(std::distance(journal.rootFiles.rbegin(), it));
            size_t originalIndex = journal.rootFiles.size() - 1 - index;
            const std::string& name = *it;
            const bool hadTarget = journal.rootHadTarget[originalIndex];
            const fs::path target = root / fs::u8path(name);
            const fs::path backup = rootBackupPath(root, name, journal.txId);
            if (hadTarget) {
                if (fs.exists(backup)) {
                    if (fs.isLink(backup) || !fs.isRegularFile(backup)) {
                        ok = false;
                        error = "backup is not a plain regular file: " + name;
                    } else if (!fs.replaceFile(backup, target, stepError)) {
                        ok = false;
                        error = "cannot restore " + name + " backup: " + stepError;
                    }
                } else if (!fs.exists(target)) {
                    ok = false;
                    error = "backup is missing for " + name + "; backups retained";
                }
            } else {
                if (fs.exists(target) && !removeOwnedTemp(fs, target, stepError)) {
                    ok = false;
                    error = "cannot remove newly promoted file " + name + ": " + stepError;
                }
            }
        }
    }
    if (!restoreOldCurrent(fs, root, journal, stepError)) {
        ok = false;
        error = "cannot restore current.json during recovery: " + stepError;
    }
    if (!ok) {
        // Retain journal and backups for a later recovery attempt.
        return false;
    }
    if (!cleanupJournalPaths(fs, root, journal, stepError)) {
        error = "recovered state but cannot clean transaction files: " + stepError;
        return false;
    }
    if (!removeOwnedTemp(fs, journalPath(root), stepError)) {
        error = "recovered state but cannot remove transaction journal: " + stepError;
        return false;
    }
    return true;
}

// Finalize an activated transaction (new state committed). Removes only transaction-owned backups/staging.
bool finalizeActivated(InstallerFs& fs, const fs::path& root, const Journal& journal, std::string& error) {
    if (!cleanupJournalPaths(fs, root, journal, error)) return false;
    if (!removeOwnedTemp(fs, journalPath(root), error)) return false;
    return true;
}

bool recoverTransaction(InstallerFs& fs, const fs::path& root, std::string& error) {
    Journal journal;
    bool present = false;
    if (!loadJournal(fs, root, journal, present, error)) return false;
    if (!present) return true;
    if (journal.phase == "activated") return finalizeActivated(fs, root, journal, error);
    return rollbackJournal(fs, root, journal, error);
}

bool recoverLegacyOwnedBackups(InstallerFs& fs, const fs::path& root, const std::string& version,
                               std::string& error) {
    // Restore exact prototype backup names only when the corresponding target is missing. Never overwrite an
    // existing target and never touch links or generic dot directories.
    auto restoreIfMissing = [&](const fs::path& backup, const fs::path& target, bool directory) -> bool {
        if (!fs.exists(backup)) return true;
        if (fs.isLink(backup)) {
            error = "refusing to restore link/reparse point: " + backup.u8string();
            return false;
        }
        if (directory ? !fs.isDirectory(backup) : !fs.isRegularFile(backup)) {
            error = "legacy backup has unexpected type: " + backup.u8string();
            return false;
        }
        if (fs.exists(target)) return true;
        if (!fs.renamePath(backup, target, error)) return false;
        return true;
    };
    const fs::path versionsDir = root / "versions";
    if (fs.isDirectory(versionsDir) && launcher::isSafeVersionName(version)) {
        if (!restoreIfMissing(versionsDir / fs::u8path("." + version + ".old.tmp"),
                              versionsDir / fs::u8path(version), true)) {
            return false;
        }
    }
    if (!restoreIfMissing(root / ".xmusic-runtime.old.tmp", root / "runtime", true)) return false;
    static const char* kManagedFiles[] = {"xMusic.exe", "manifest.json", "xmusic.ico", "Uninstall xMusic.exe",
                                          launcher::INSTALL_MARKER_NAME};
    for (const char* name : kManagedFiles) {
        if (!restoreIfMissing(root / ("." + std::string(name) + ".old.tmp"), root / name, false)) return false;
    }
    return true;
}

bool cleanupLegacyOwnedStaging(InstallerFs& fs, const fs::path& root, std::string& error) {
    // Exact legacy transaction-owned names from the original Wave 5a prototype (never generic dot/.tmp dirs).
    const fs::path versionsDir = root / "versions";
    if (fs.isDirectory(versionsDir)) {
        std::vector<std::string> names;
        if (!fs.listDirectory(versionsDir, names, error)) return false;
        for (const std::string& name : names) {
            if (!launcher::isOwnedVersionStagingName(name)) continue;
            const fs::path path = childPath(versionsDir, name);
            if (fs.isLink(path) || !fs.isDirectory(path)) continue;
            if (!fs.removeTree(path, error)) return false;
        }
    }
    std::vector<fs::path> legacy = {
        root / ".xmusic-runtime.new.tmp",
        root / ".xmusic-runtime.old.tmp",
        root / "current.json.tmp",
        root / ".xMusic.exe.new.tmp",
        root / ".xMusic.exe.old.tmp",
        root / ".manifest.json.new.tmp",
        root / ".manifest.json.old.tmp",
        root / ".xmusic.ico.new.tmp",
        root / ".xmusic.ico.old.tmp",
        root / ".Uninstall xMusic.exe.new.tmp",
        root / ".Uninstall xMusic.exe.old.tmp",
        root / (std::string(".") + launcher::INSTALL_MARKER_NAME + ".new.tmp"),
        root / (std::string(".") + launcher::INSTALL_MARKER_NAME + ".old.tmp"),
    };
    for (const fs::path& path : legacy) {
        if (!fs.exists(path)) continue;
        if (fs.isLink(path)) {
            error = "refusing to touch link/reparse point at " + path.u8string();
            return false;
        }
        if (!fs.removeTree(path, error)) return false;
    }
    return true;
}

class ScopedInstallerLock {
public:
    ScopedInstallerLock(InstallerFs& fs, fs::path root, std::string& error) : fs_(fs), root_(std::move(root)) {
        acquired_ = fs_.acquireInstallLock(root_, error);
    }
    ~ScopedInstallerLock() { release(); }
    void release() {
        if (acquired_) {
            fs_.releaseInstallLock(root_);
            acquired_ = false;
        }
    }
    bool ok() const { return acquired_; }

private:
    InstallerFs& fs_;
    fs::path root_;
    bool acquired_ = false;
};

bool installerCompleteVersion(InstallerFs& fs, const fs::path& root, const std::string& version,
                              std::string& reason) {
    if (!launcher::isSafeVersionName(version)) {
        reason = "unsafe version name";
        return false;
    }
    if (!fs.isDirectory(root / "versions")) {
        reason = "versions directory missing";
        return false;
    }
    const fs::path versionDir = root / "versions" / fs::u8path(version);
    if (!fs.isDirectory(versionDir)) {
        reason = "version directory missing";
        return false;
    }
    const fs::path appDir = versionDir / "app";
    if (!fs.isDirectory(appDir)) {
        reason = "app directory missing";
        return false;
    }
    if (!validateAppStructure(fs, appDir, reason)) return false;
    if (!validateVersionManifestAt(fs, versionDir, appDir, version, reason)) return false;
    // If the root manifest describes this exact version, validate its full app inventory/hashes too.
    const fs::path manifestPath = root / "manifest.json";
    if (fs.isRegularFile(manifestPath)) {
        std::string raw;
        std::string readError;
        if (fs.readFileCapped(manifestPath, launcher::MAX_MANIFEST_BYTES, raw, readError)) {
            manifest::ReleaseManifest manifestValue;
            std::string parseError;
            if (manifest::parseReleaseManifest(raw, manifestValue, parseError) && manifestValue.version == version) {
                if (!manifest::validateManifestAppEntries(manifestValue, version, parseError)) {
                    reason = parseError;
                    return false;
                }
                const std::string prefix = "versions/" + version + "/app/";
                std::map<std::string, bool> listed;
                for (const manifest::FileEntry& entry : manifestValue.appFiles) {
                    const std::string rel = entry.path.substr(prefix.size());
                    listed[rel] = true;
                    const fs::path actual = childPath(appDir, rel);
                    if (!fs.isRegularFile(actual)) {
                        reason = "manifest app file missing: " + entry.path;
                        return false;
                    }
                    std::string hash;
                    uint64_t size = 0;
                    if (!fs.hashFileSha256(actual, 1024ull * 1024ull * 1024ull, hash, size, parseError)) {
                        reason = "cannot hash app file: " + parseError;
                        return false;
                    }
                    if (size != entry.size || hash != entry.sha256) {
                        reason = "manifest hash mismatch: " + entry.path;
                        return false;
                    }
                }
                std::vector<std::string> actualFiles;
                std::string walkError;
                size_t visited = 0;
                if (!collectRelativeFiles(fs, appDir, "", actualFiles, walkError, visited)) {
                    reason = walkError;
                    return false;
                }
                if (actualFiles.size() != listed.size()) {
                    reason = "manifest inventory does not match app files";
                    return false;
                }
                for (const std::string& rel : actualFiles) {
                    if (listed.find(rel) == listed.end()) {
                        reason = "unlisted app file: " + rel;
                        return false;
                    }
                }
            }
        }
    }
    reason.clear();
    return true;
}

bool validatePlainWipePath(InstallerFs& fs, const fs::path& root, const fs::path& candidate,
                           const UninstallRequest& request, std::string& error) {
    if (candidate.empty() || !candidate.is_absolute()) {
        error = "invalid user data wipe target: " + candidate.u8string();
        return false;
    }
    const fs::path filename = candidate.filename();
    const std::string lowerName = lowerAscii(filename.u8string());
    if (lowerName != "xmusic" && lowerName != "xmusic-unified") {
        error = "user data wipe target is not a recognized xMusic profile location: " + candidate.u8string();
        return false;
    }
    fs::path canonicalCandidate;
    if (!fs.canonicalPath(candidate, canonicalCandidate, error)) {
        error = "cannot canonicalize user data wipe target: " + error;
        return false;
    }
    if (canonicalCandidate == canonicalCandidate.root_path() || canonicalCandidate.parent_path().empty()) {
        error = "refusing to wipe a protected root";
        return false;
    }
    // Reject links/reparse points anywhere along existing ancestors of the target.
    fs::path cursor = candidate;
    for (int depth = 0; depth < 64; ++depth) {
        if (fs.exists(cursor) && fs.isLink(cursor)) {
            error = "user data wipe target path contains a link/reparse point: " + cursor.u8string();
            return false;
        }
        if (cursor.parent_path() == cursor || cursor.parent_path().empty()) break;
        cursor = cursor.parent_path();
    }
    // With explicit allowed profile roots, require a direct child of one of them. When none are supplied
    // (portable/fake callers), the recognized xMusic/xMusic-Unified basename rule above still constrains targets.
    if (!request.allowedProfileRoots.empty()) {
        bool recognized = false;
        for (const fs::path& allowedRaw : request.allowedProfileRoots) {
            if (allowedRaw.empty() || !allowedRaw.is_absolute()) continue;
            fs::path canonicalAllowed;
            std::string canonicalError;
            if (!fs.canonicalPath(allowedRaw, canonicalAllowed, canonicalError)) continue;
            if (canonicalAllowed == canonicalAllowed.root_path()) continue;
            if (isStrictDescendant(canonicalCandidate, canonicalAllowed) &&
                normalizeKey(canonicalCandidate.parent_path()) == normalizeKey(canonicalAllowed)) {
                recognized = true;
                break;
            }
        }
        if (!recognized) {
            error = "user data wipe target is outside recognized profile locations: " + candidate.u8string();
            return false;
        }
    }
    if (!fs.exists(candidate)) return true;
    if (fs.isLink(candidate) || !fs.isDirectory(candidate)) {
        error = "user data wipe target is not a plain directory: " + candidate.u8string();
        return false;
    }
    fs::path rootCanonical;
    std::string rootCanonicalError;
    if (!fs.canonicalPath(root, rootCanonical, rootCanonicalError)) {
        error = "cannot canonicalize install root: " + rootCanonicalError;
        return false;
    }
    if (isSameOrDescendant(canonicalCandidate, rootCanonical) ||
        isSameOrDescendant(rootCanonical, canonicalCandidate)) {
        error = "user data wipe target overlaps install root: " + candidate.u8string();
        return false;
    }
    bool linkFound = false;
    fs::path locked;
    std::string scanError;
    if (!scanTreeForLinksAndLocks(fs, candidate, linkFound, locked, scanError)) {
        error = "cannot inspect user data target: " + scanError;
        return false;
    }
    if (linkFound) {
        error = "user data target contains a link/reparse point: " + scanError;
        return false;
    }
    if (!locked.empty()) {
        error = "user data target is in use (locked): " + locked.u8string();
        return false;
    }
    return true;
}

void safeRemove(InstallerFs& fs, const fs::path& path) {
    if (!fs.exists(path)) return;
    if (fs.isLink(path)) return;
    std::string ignored;
    fs.removeTree(path, ignored);
}

}  // namespace

InstallResult installRelease(InstallerFs& fs, const InstallRequest& request) {
    InstallResult result;
    std::string validationError;
    const fs::path& source = request.sourceImage;
    const fs::path& root = request.installRoot;
    const std::string& version = request.version;

    if (!launcher::isSafeVersionName(version)) {
        result.error = "invalid version name: " + version;
        return result;
    }
    if (source.empty() || root.empty()) {
        result.error = "source image and install root are required";
        return result;
    }
    if (isSameOrDescendant(source, root) || isSameOrDescendant(root, source)) {
        result.error = "source image and install root must not overlap";
        return result;
    }

    std::unique_ptr<ScopedInstallerLock> lock;
    bool rootExists = fs.exists(root);
    bool existingInstallOwned = false;
    bool freshRootNeedsLock = false;
    const fs::path probeMarker = root / launcher::INSTALL_MARKER_NAME;
    auto validateMarkerReadOnly = [&](bool& owned) -> bool {
        if (fs.exists(probeMarker)) {
            if (!fs.isRegularFile(probeMarker)) {
                result.error = "installation ownership marker is not a plain regular file";
                return false;
            }
            std::string markerContent;
            if (!fs.readFileCapped(probeMarker, 4096, markerContent, validationError) ||
                markerContent != launcher::INSTALL_MARKER_CONTENT) {
                result.error = "installation ownership marker content is invalid";
                return false;
            }
            owned = true;
            return true;
        }
        static const char* kOwnedProbe[] = {"xMusic.exe", "manifest.json", "runtime", "versions", "current.json",
                                            TRANSACTION_JOURNAL_NAME};
        for (const char* name : kOwnedProbe) {
            if (fs.exists(root / name)) {
                result.error = "install root is not an owned xMusic installation (missing ownership marker)";
                return false;
            }
        }
        owned = false;
        return true;
    };

    if (rootExists) {
        if (fs.isLink(root) || !fs.isDirectory(root)) {
            result.error = "install root exists but is not a plain directory";
            return result;
        }
        if (!validateMarkerReadOnly(existingInstallOwned)) return result;
        if (existingInstallOwned) {
            std::string lockError;
            lock = std::make_unique<ScopedInstallerLock>(fs, root, lockError);
            if (!lock->ok()) {
                result.error = "cannot acquire installation lock: " + lockError;
                return result;
            }
            // Re-validate marker under the lock before recovering/installing.
            bool stillOwned = false;
            if (!validateMarkerReadOnly(stillOwned) || !stillOwned) {
                if (result.error.empty()) result.error = "installation ownership changed concurrently";
                return result;
            }
            // Recover any persisted interrupted transaction before validating the new request/source, so a failed
            // next upgrade cannot lose the previous installation/backup.
            std::string recoveryError;
            if (!recoverTransaction(fs, root, recoveryError)) {
                result.error = "cannot recover interrupted transaction: " + recoveryError;
                return result;
            }
        } else {
            freshRootNeedsLock = true;
        }
    }

    manifest::ReleaseManifest sourceManifest;
    if (!validateReleaseSource(fs, source, version, sourceManifest, validationError)) {
        result.error = "source image is invalid: " + validationError;
        return result;
    }

    if (!rootExists) {
        if (!fs.createDirectory(root, validationError)) {
            result.error = "cannot create install root: " + validationError;
            return result;
        }
        rootExists = true;
        std::string lockError;
        lock = std::make_unique<ScopedInstallerLock>(fs, root, lockError);
        if (!lock->ok()) {
            result.error = "cannot acquire installation lock: " + lockError;
            return result;
        }
    } else if (freshRootNeedsLock) {
        std::string lockError;
        lock = std::make_unique<ScopedInstallerLock>(fs, root, lockError);
        if (!lock->ok()) {
            result.error = "cannot acquire installation lock: " + lockError;
            return result;
        }
        bool ownedNow = false;
        if (!validateMarkerReadOnly(ownedNow) || ownedNow) {
            if (result.error.empty()) result.error = "install root changed concurrently before install";
            return result;
        }
    }

    const fs::path markerPath = root / launcher::INSTALL_MARKER_NAME;
    if (existingInstallOwned) {
        bool stillOwned = false;
        if (!validateMarkerReadOnly(stillOwned) || !stillOwned) {
            if (result.error.empty()) result.error = "installation ownership marker changed concurrently";
            return result;
        }
    } else {
        bool ownedUnexpectedly = false;
        if (!validateMarkerReadOnly(ownedUnexpectedly) || ownedUnexpectedly) {
            if (result.error.empty()) result.error = "install root ownership changed concurrently";
            return result;
        }
    }

    const fs::path versionsDir = root / "versions";
    if (fs.exists(versionsDir)) {
        if (fs.isLink(versionsDir) || !fs.isDirectory(versionsDir)) {
            result.error = "versions/ exists but is not a plain directory";
            return result;
        }
    }
    const fs::path runtimeDir = root / "runtime";
    if (fs.exists(runtimeDir)) {
        if (fs.isLink(runtimeDir) || !fs.isDirectory(runtimeDir)) {
            result.error = "runtime/ exists but is not a plain directory";
            return result;
        }
        if (!checkNoLinksOrLocks(fs, runtimeDir, "runtime/", validationError)) {
            result.error = validationError;
            return result;
        }
    }
    const fs::path versionDir = versionsDir / fs::u8path(version);
    if (fs.exists(versionDir)) {
        if (fs.isLink(versionDir) || !fs.isDirectory(versionDir)) {
            result.error = "target version directory is not plain";
            return result;
        }
        if (!checkNoLinksOrLocks(fs, versionDir, "versions/" + version, validationError)) {
            result.error = validationError;
            return result;
        }
        if (fs.isLocked(versionDir, validationError)) {
            result.error = "target version directory is locked: " + version;
            return result;
        }
    }

    static const char* kManagedFiles[] = {"xMusic.exe", "manifest.json", "xmusic.ico", "Uninstall xMusic.exe",
                                          launcher::INSTALL_MARKER_NAME};
    std::vector<std::string> rootFilesToPromote;
    for (const char* name : kManagedFiles) {
        const fs::path src = source / name;
        if (!fs.exists(src)) continue;
        rootFilesToPromote.push_back(name);
        const fs::path target = root / name;
        if (!fs.exists(target)) continue;
        if (fs.isLink(target) || !fs.isRegularFile(target)) {
            result.error = std::string("target is not a plain regular file: ") + name;
            return result;
        }
        std::string lockError;
        if (fs.isLocked(target, lockError)) {
            result.error = std::string("target file is in use (locked): ") + name;
            return result;
        }
        if (!lockError.empty()) {
            result.error = std::string("lock probe failed for ") + name + ": " + lockError;
            return result;
        }
    }

    const fs::path currentPath = root / "current.json";
    bool existingCurrentPlain = false;
    launcher::CurrentState existingState;
    bool existingStateParsed = false;
    std::string existingCurrentRaw;
    if (fs.exists(currentPath)) {
        if (fs.isLink(currentPath) || !fs.isRegularFile(currentPath)) {
            result.error = "current.json exists but is not a plain regular file";
            return result;
        }
        std::string lockError;
        if (fs.isLocked(currentPath, lockError)) {
            result.error = "current.json is in use (locked)";
            return result;
        }
        if (!lockError.empty()) {
            result.error = "lock probe failed for current.json: " + lockError;
            return result;
        }
        existingCurrentPlain = true;
        std::string readError;
        if (!fs.readFileCapped(currentPath, launcher::MAX_CURRENT_JSON_BYTES, existingCurrentRaw, readError)) {
            result.error = "current.json is unreadable or oversized: " + readError;
            return result;
        }
        std::string parseError;
        existingStateParsed = launcher::parseCurrentJson(existingCurrentRaw, existingState, parseError);
    }

    // Determine rollback target / pending upgrade semantics.
    std::string previous;
    bool upgraded = false;
    if (existingCurrentPlain && existingStateParsed) {
        if (versionIdentity(existingState.version) != versionIdentity(version)) {
            upgraded = true;
            if (existingState.pending) {
                // Preserve the last confirmed version across pending upgrades; never select the pending version.
                if (launcher::isSafeVersionName(existingState.previous) &&
                    versionIdentity(existingState.previous) != versionIdentity(version) &&
                    versionIdentity(existingState.previous) != versionIdentity(existingState.version)) {
                    std::string reason;
                    if (installerCompleteVersion(fs, root, existingState.previous, reason)) {
                        previous = existingState.previous;
                    }
                }
                if (previous.empty()) {
                    result.error =
                        "cannot upgrade while the pending version has no usable confirmed rollback target";
                    return result;
                }
            } else {
                std::string reason;
                if (launcher::isSafeVersionName(existingState.version) &&
                    versionIdentity(existingState.version) != versionIdentity(version) &&
                    installerCompleteVersion(fs, root, existingState.version, reason)) {
                    previous = existingState.version;
                }
            }
        } else {
            // Reinstall of the same version: preserve the last confirmed rollback target when still valid.
            if (launcher::isSafeVersionName(existingState.previous) &&
                versionIdentity(existingState.previous) != versionIdentity(version)) {
                std::string reason;
                if (installerCompleteVersion(fs, root, existingState.previous, reason)) {
                    previous = existingState.previous;
                }
            }
            upgraded = !previous.empty();
        }
    } else {
        // Missing/corrupt state: preserve the newest complete existing version as rollback target.
        std::string newest;
        if (fs.isDirectory(versionsDir)) {
            std::vector<std::string> names;
            std::string listError;
            if (fs.listDirectory(versionsDir, names, listError)) {
                for (const std::string& name : names) {
                    if (versionIdentity(name) == versionIdentity(version) || !launcher::isSafeVersionName(name)) continue;
                    std::string reason;
                    if (!installerCompleteVersion(fs, root, name, reason)) continue;
                    if (newest.empty() || compareVersionNames(name, newest) > 0) newest = name;
                }
            }
        }
        if (!newest.empty()) {
            previous = newest;
            upgraded = true;
        }
    }
    result.previousVersion = previous;
    result.freshInstall = !upgraded;
    result.upgraded = upgraded;

    // Runtime compatibility: if the existing runtime tree exactly matches the release's runtime digest, keep it
    // untouched (preserving a compatible runtime while the new version is pending).
    bool runtimeCompatible = false;
    if (fs.isDirectory(runtimeDir)) {
        std::vector<std::string> runtimeRel;
        std::string walkError;
        size_t visited = 0;
        if (collectRelativeFiles(fs, runtimeDir, "", runtimeRel, walkError, visited)) {
            std::string existingRuntimeHash;
            if (computeTreeHash(fs, runtimeDir, runtimeRel, existingRuntimeHash, walkError) &&
                existingRuntimeHash == sourceManifest.runtimeSha256) {
                runtimeCompatible = true;
            }
        }
    }

    // Clean exact legacy owned staging names only inside an already owned installation (no generic dot/.tmp dirs).
    if (existingInstallOwned) {
        if (!recoverLegacyOwnedBackups(fs, root, version, validationError) ||
            !cleanupLegacyOwnedStaging(fs, root, validationError)) {
            result.error = "cannot clean stale transaction staging: " + validationError;
            return result;
        }
    }

    Journal journal;
    journal.txId = "tx" + std::to_string(request.nowSeconds) + "-" + std::to_string(nextNonce());
    journal.version = version;
    journal.previous = previous;
    journal.phase = "prepared";
    journal.hadVersion = fs.exists(versionDir);
    journal.hadRuntime = fs.exists(runtimeDir);
    journal.runtimeKeep = runtimeCompatible;
    journal.hadCurrent = existingCurrentPlain;
    journal.oldCurrent = existingCurrentRaw;
    journal.rootFiles = rootFilesToPromote;
    for (const std::string& name : rootFilesToPromote) journal.rootHadTarget.push_back(fs.exists(root / name));

    const fs::path appStage = versionStagePath(root, version, journal.txId);
    const fs::path appOld = versionOldPath(root, version, journal.txId);
    const fs::path runtimeStage = runtimeStagePath(root, journal.txId);
    const fs::path runtimeOld = runtimeOldPath(root, journal.txId);
    const fs::path currentTmp = stateTempPath(root, journal.txId);

    if (!fs.exists(versionsDir)) {
        if (!fs.createDirectory(versionsDir, validationError)) {
            result.error = "cannot create versions/: " + validationError;
            return result;
        }
    }
    // Write the ownership marker before the first journal so a crash during a fresh install never leaves an
    // unowned journal that later recovery/cleanup would have to guess about.
    if (!fs.exists(markerPath)) {
        if (!fs.writeFileExclusive(markerPath, launcher::INSTALL_MARKER_CONTENT, validationError) &&
            !fs.isRegularFile(markerPath)) {
            result.error = "cannot create installation ownership marker: " + validationError;
            return result;
        }
    }
    if (!saveJournal(fs, root, journal, validationError)) {
        result.error = "cannot persist transaction journal: " + validationError;
        return result;
    }

    auto failPrepared = [&](const std::string& message) {
        std::string cleanupError;
        Journal current;
        bool present = false;
        if (loadJournal(fs, root, current, present, cleanupError) && present) {
            if (!rollbackJournal(fs, root, current, cleanupError)) {
                result.error = message + "; rollback incomplete: " + cleanupError;
                return result;
            }
        } else {
            std::string ignored;
            cleanupJournalPaths(fs, root, journal, ignored);
            safeRemove(fs, journalPath(root));
        }
        if (!existingInstallOwned && fs.isRegularFile(markerPath)) {
            std::string ignored;
            fs.removeTree(markerPath, ignored);
        }
        result.error = message;
        return result;
    };

    // ---- Staging phase (journal phase=prepared; no promoted targets touched) ----
    if (!fs.copyTree(source / "versions" / fs::u8path(version), appStage, validationError)) {
        return failPrepared("cannot stage app image: " + validationError);
    }
    // Validate staged app against the manifest inventory/hashes and structural requirements.
    {
        std::vector<std::string> stagedFiles;
        std::string walkError;
        size_t visited = 0;
        if (!collectRelativeFiles(fs, appStage / "app", "", stagedFiles, walkError, visited)) {
            return failPrepared("staged app image is invalid: " + walkError);
        }
        const std::string prefix = "versions/" + version + "/app/";
        std::map<std::string, bool> expected;
        for (const manifest::FileEntry& entry : sourceManifest.appFiles) {
            const std::string rel = entry.path.substr(prefix.size());
            expected[rel] = true;
            const fs::path actual = childPath(appStage / "app", rel);
            std::string hash;
            uint64_t size = 0;
            if (!fs.hashFileSha256(actual, 1024ull * 1024ull * 1024ull, hash, size, walkError)) {
                return failPrepared("staged app file is missing or unreadable: " + entry.path);
            }
            if (size != entry.size || hash != entry.sha256) {
                return failPrepared("staged app file hash mismatch: " + entry.path);
            }
        }
        if (stagedFiles.size() != expected.size()) {
            return failPrepared("staged app inventory does not match manifest");
        }
        for (const std::string& rel : stagedFiles) {
            if (expected.find(rel) == expected.end()) return failPrepared("staged app contains unlisted file: " + rel);
        }
        if (!validateAppStructure(fs, appStage / "app", validationError)) {
            return failPrepared("staged app structure is incomplete: " + validationError);
        }
        const fs::path stagedVersionManifest = appStage / "version-manifest.json";
        if (fs.exists(stagedVersionManifest)) {
            if (!validateVersionManifestAt(fs, appStage, appStage / "app", version, validationError)) {
                return failPrepared("staged version manifest is invalid: " + validationError);
            }
        } else {
            manifest::VersionManifest versionManifest;
            versionManifest.schemaVersion = 1;
            versionManifest.version = version;
            for (const manifest::FileEntry& entry : sourceManifest.appFiles) {
                manifest::FileEntry relativeEntry = entry;
                relativeEntry.path = entry.path.substr(prefix.size());
                versionManifest.files.push_back(relativeEntry);
            }
            if (!fs.writeFileExclusive(stagedVersionManifest, manifest::serializeVersionManifest(versionManifest),
                                       validationError)) {
                return failPrepared("cannot write staged version manifest: " + validationError);
            }
        }
    }
    if (!runtimeCompatible) {
        if (!fs.copyTree(source / "runtime", runtimeStage, validationError)) {
            return failPrepared("cannot stage runtime: " + validationError);
        }
        if (!fs.isRegularFile(runtimeStage / "bin" / "javaw.exe")) {
            return failPrepared("staged runtime/bin/javaw.exe is missing");
        }
        std::string runtimeHash;
        std::vector<std::string> runtimeRel;
        std::string walkError;
        size_t visited = 0;
        if (!collectRelativeFiles(fs, runtimeStage, "", runtimeRel, walkError, visited) ||
            !computeTreeHash(fs, runtimeStage, runtimeRel, runtimeHash, walkError) ||
            runtimeHash != sourceManifest.runtimeSha256) {
            return failPrepared("staged runtime does not match manifest runtime hash");
        }
    }
    for (const std::string& name : rootFilesToPromote) {
        if (!fs.copyFile(source / name, rootStagePath(root, name, journal.txId), validationError)) {
            return failPrepared("cannot stage " + name + ": " + validationError);
        }
    }

    // ---- Commit phase with persisted journal phases ----
    auto failCommit = [&](const std::string& message) {
        Journal current;
        std::string loadError;
        bool present = false;
        if (loadJournal(fs, root, current, present, loadError) && present) {
            if (!rollbackJournal(fs, root, current, loadError)) {
                result.error = message + "; rollback incomplete (journal/backups retained): " + loadError;
                return result;
            }
        } else {
            result.error = message + "; cannot reload journal for rollback: " + loadError;
            return result;
        }
        result.error = message;
        return result;
    };

    journal.phase = "version";
    if (!saveJournal(fs, root, journal, validationError)) return failPrepared("cannot update journal: " + validationError);
    if (journal.hadVersion) {
        if (!fs.renamePath(versionDir, appOld, validationError)) {
            return failCommit("cannot move existing version aside: " + validationError);
        }
    }
    if (!fs.renamePath(appStage, versionDir, validationError)) {
        return failCommit("cannot promote staged app version: " + validationError);
    }

    if (!runtimeCompatible) {
        journal.phase = "runtime";
        if (!saveJournal(fs, root, journal, validationError)) {
            return failCommit("cannot update journal: " + validationError);
        }
        if (journal.hadRuntime) {
            if (!fs.renamePath(runtimeDir, runtimeOld, validationError)) {
                return failCommit("cannot move existing runtime aside: " + validationError);
            }
        }
        if (!fs.renamePath(runtimeStage, runtimeDir, validationError)) {
            return failCommit("cannot promote staged runtime: " + validationError);
        }
    }

    journal.phase = "files";
    if (!saveJournal(fs, root, journal, validationError)) {
        return failCommit("cannot update journal: " + validationError);
    }
    for (const std::string& name : rootFilesToPromote) {
        const fs::path target = root / name;
        const bool hadTarget = fs.exists(target);
        if (hadTarget) {
            if (!fs.copyFile(target, rootBackupPath(root, name, journal.txId), validationError)) {
                return failCommit("cannot back up " + name + ": " + validationError);
            }
        }
        if (!fs.replaceFile(rootStagePath(root, name, journal.txId), target, validationError)) {
            return failCommit("cannot replace " + name + ": " + validationError);
        }
    }

    launcher::CurrentState next;
    next.version = version;
    next.previous = previous;
    next.pending = !previous.empty();
    next.tries = 0;
    next.startedAt = previous.empty() ? request.nowSeconds : 0;
    next.rolledBackFrom.clear();
    const std::string serialized = launcher::serializeCurrentJson(next);
    if (fs.exists(currentTmp)) {
        if (!removeOwnedTemp(fs, currentTmp, validationError)) {
            return failCommit("cannot clean existing state temp: " + validationError);
        }
    }
    if (!fs.writeFileExclusive(currentTmp, serialized, validationError)) {
        return failCommit("cannot write staged current.json: " + validationError);
    }
    if (!fs.replaceFile(currentTmp, currentPath, validationError)) {
        return failCommit("cannot activate current.json: " + validationError);
    }

    journal.phase = "activated";
    if (!saveJournal(fs, root, journal, validationError)) {
        // Current state is committed; proceed to cleanup and report journal update failure honestly.
        return failCommit("cannot mark transaction activated: " + validationError);
    }

    // ---- Success cleanup (only transaction-owned backups/staging) ----
    result.ok = true;
    result.runtimeReplaced = !runtimeCompatible;
    result.runtimeKeptCompatible = runtimeCompatible;
    result.launcherReplaced = true;
    std::string cleanupError;
    if (!cleanupJournalPaths(fs, root, journal, cleanupError)) {
        result.ok = false;
        result.error = "installed but cleanup failed: " + cleanupError;
        return result;
    }
    if (!removeOwnedTemp(fs, journalPath(root), cleanupError)) {
        result.ok = false;
        result.error = "installed but cannot remove transaction journal: " + cleanupError;
        return result;
    }
    cleanupLegacyOwnedStaging(fs, root, cleanupError);
    return result;
}

UninstallResult uninstallRelease(InstallerFs& fs, const UninstallRequest& request) {
    UninstallResult result;
    const fs::path& root = request.installRoot;
    if (root.empty()) {
        result.error = "install root is required";
        return result;
    }
    if (!root.is_absolute() || root == root.root_path()) {
        result.error = "install root must be an absolute non-root path";
        return result;
    }
    if (request.wipeUserData && !request.wipeConfirmed) {
        result.error = "user data wipe requires explicit confirmation";
        return result;
    }
    if (!fs.exists(root)) {
        result.ok = true;
        return result;
    }
    if (fs.isLink(root) || !fs.isDirectory(root)) {
        result.error = "install root is not a plain directory";
        return result;
    }

    // Require validated ownership marker BEFORE creating the lock file or touching anything.
    std::string markerError;
    const fs::path markerPath = root / launcher::INSTALL_MARKER_NAME;
    auto checkMarker = [&]() -> bool {
        if (!fs.isRegularFile(markerPath)) {
            result.error = "refusing to uninstall an unmarked directory: installation ownership marker is missing";
            return false;
        }
        std::string markerContent;
        if (!fs.readFileCapped(markerPath, 4096, markerContent, markerError) ||
            markerContent != launcher::INSTALL_MARKER_CONTENT) {
            result.error = "refusing to uninstall: installation ownership marker content is invalid";
            return false;
        }
        return true;
    };
    if (!checkMarker()) return result;
    std::string lockError;
    ScopedInstallerLock lock(fs, root, lockError);
    if (!lock.ok()) {
        result.error = "cannot acquire installation lock: " + lockError;
        return result;
    }
    if (!checkMarker()) return result;
    std::string recoveryError;
    if (!recoverTransaction(fs, root, recoveryError)) {
        result.error = "cannot recover interrupted transaction before uninstall: " + recoveryError;
        return result;
    }

    // Preflight wipe targets (canonicalized, recognized profile locations, protected/overlapping rejection).
    std::vector<fs::path> wipeTargets;
    if (request.wipeUserData) {
        for (const fs::path& dir : request.userDataDirs) {
            if (!validatePlainWipePath(fs, root, dir, request, markerError)) {
                result.error = markerError;
                return result;
            }
            fs::path canonical;
            if (!fs.canonicalPath(dir, canonical, markerError)) {
                result.error = "cannot canonicalize wipe target: " + markerError;
                return result;
            }
            for (const fs::path& existing : wipeTargets) {
                fs::path existingCanonical;
                if (fs.canonicalPath(existing, existingCanonical, markerError) &&
                    (isSameOrDescendant(canonical, existingCanonical) ||
                     isSameOrDescendant(existingCanonical, canonical))) {
                    result.error = "user data wipe targets overlap: " + dir.u8string();
                    return result;
                }
            }
            wipeTargets.push_back(dir);
        }
    }

    static const char* kManagedFiles[] = {
        "xMusic.exe", "Uninstall xMusic.exe", "xmusic.ico", "manifest.json", "current.json",
    };
    static const char* kManagedDirs[] = {"runtime", "versions"};

    // Preflight links/locks over managed entries.
    std::string preflightError;
    for (const char* name : kManagedFiles) {
        const fs::path path = root / name;
        if (!fs.exists(path)) continue;
        if (fs.isLink(path) || !fs.isRegularFile(path)) {
            result.error = std::string("managed entry is not a plain regular file: ") + name;
            return result;
        }
        std::string probeError;
        if (fs.isLocked(path, probeError)) {
            result.error = std::string("managed file is in use (locked): ") + name;
            return result;
        }
        if (!probeError.empty()) {
            result.error = std::string("lock probe failed for ") + name + ": " + probeError;
            return result;
        }
    }
    for (const char* name : kManagedDirs) {
        const fs::path path = root / name;
        if (!fs.exists(path)) continue;
        if (fs.isLink(path) || !fs.isDirectory(path)) {
            result.error = std::string("managed directory is not plain: ") + name;
            return result;
        }
        if (!checkNoLinksOrLocks(fs, path, name, preflightError)) {
            result.error = preflightError;
            return result;
        }
    }

    // Remove managed entries; preserve unrelated files/user data by default.
    for (const char* name : kManagedFiles) {
        const fs::path path = root / name;
        if (!fs.exists(path)) continue;
        std::string removeError;
        if (!fs.removeTree(path, removeError)) {
            result.error = std::string("cannot remove ") + name + ": " + removeError;
            return result;
        }
        result.removedEntries.push_back(name);
    }
    for (const char* name : kManagedDirs) {
        const fs::path path = root / name;
        if (!fs.exists(path)) continue;
        if (std::string(name) == "versions") {
            std::vector<std::string> names;
            std::string listError;
            if (!fs.listDirectory(path, names, listError)) {
                result.error = "cannot list versions/: " + listError;
                return result;
            }
            for (const std::string& entryName : names) {
                const fs::path entryPath = childPath(path, entryName);
                if (fs.isLink(entryPath)) continue;
                if (!fs.isDirectory(entryPath)) continue;
                const bool staging = launcher::isOwnedVersionStagingName(entryName);
                if (!staging) {
                    if (!launcher::isSafeVersionName(entryName)) continue;
                    std::string reason;
                    if (!installerCompleteVersion(fs, root, entryName, reason)) continue;
                }
                std::string removeError;
                if (!fs.removeTree(entryPath, removeError)) {
                    result.error = "cannot remove versions/" + entryName + ": " + removeError;
                    return result;
                }
            }
            std::vector<std::string> remaining;
            if (!fs.listDirectory(path, remaining, listError)) {
                result.error = "cannot list versions/: " + listError;
                return result;
            }
            if (remaining.empty()) {
                if (!fs.removeTree(path, listError)) {
                    result.error = "cannot remove versions/: " + listError;
                    return result;
                }
                result.removedEntries.push_back("versions");
            }
        } else {
            std::string removeError;
            if (!fs.removeTree(path, removeError)) {
                result.error = std::string("cannot remove ") + name + "/: " + removeError;
                return result;
            }
            result.removedEntries.push_back(std::string(name) + "/");
        }
    }

    if (request.wipeUserData) {
        for (const fs::path& dir : wipeTargets) {
            if (!fs.exists(dir)) continue;
            std::string removeError;
            if (!fs.removeTree(dir, removeError)) {
                result.error = "cannot wipe user data " + dir.u8string() + ": " + removeError;
                return result;
            }
            result.wipedUserData.push_back(dir.u8string());
        }
    }

    // Remove the ownership marker last among managed files.
    {
        std::string removeError;
        if (fs.exists(markerPath)) {
            if (!fs.removeTree(markerPath, removeError)) {
                result.error = "cannot remove installation marker: " + removeError;
                return result;
            }
            result.removedEntries.push_back(launcher::INSTALL_MARKER_NAME);
        }
    }
    const fs::path lockFile = root / launcher::INSTALL_LOCK_NAME;
    lock.release();
    if (fs.exists(lockFile) && !fs.isLink(lockFile) && fs.isRegularFile(lockFile)) {
        std::string ignored;
        fs.removeTree(lockFile, ignored);
    }

    std::vector<std::string> remainingRoot;
    std::string listError;
    if (fs.listDirectory(root, remainingRoot, listError) && remainingRoot.empty()) {
        std::string ignored;
        if (fs.removeTree(root, ignored)) result.rootRemoved = true;
    }

    result.ok = true;
    return result;
}

// ---------------------------------------------------------------------------------------------------------
// StdInstallerFs
// ---------------------------------------------------------------------------------------------------------

namespace {

bool stdIsLinkLike(const fs::path& path, std::error_code& ec) {
    ec.clear();
#ifdef _WIN32
    const DWORD attrs = GetFileAttributesW(path.c_str());
    if (attrs == INVALID_FILE_ATTRIBUTES) {
        ec = std::error_code(static_cast<int>(GetLastError()), std::system_category());
        return false;
    }
    return (attrs & FILE_ATTRIBUTE_REPARSE_POINT) != 0;
#else
    fs::file_status st = fs::symlink_status(path, ec);
    if (ec) return false;
    return fs::is_symlink(st);
#endif
}

bool stdCollectPlainTree(const fs::path& path, std::vector<fs::path>& dirs, std::vector<fs::path>& files,
                         std::string& error) {
    std::error_code ec;
    fs::file_status st = fs::symlink_status(path, ec);
    if (ec) {
        error = ec.message();
        return false;
    }
    if (!fs::exists(st)) return true;
    if (fs::is_symlink(st)) {
        error = "link/reparse point not allowed: " + path.u8string();
        return false;
    }
    std::error_code linkEc;
    if (stdIsLinkLike(path, linkEc)) {
        error = "link/reparse point not allowed: " + path.u8string();
        return false;
    }
    if (fs::is_directory(st)) {
        dirs.push_back(path);
        fs::directory_iterator it(path, ec);
        if (ec) {
            error = ec.message();
            return false;
        }
        for (const auto& entry : it) {
            if (!stdCollectPlainTree(entry.path(), dirs, files, error)) return false;
        }
        return true;
    }
    if (fs::is_regular_file(st)) {
        files.push_back(path);
        return true;
    }
    error = "unsupported entry: " + path.u8string();
    return false;
}

bool stdCopyTreeImpl(const fs::path& src, const fs::path& dst, std::string& error) {
    std::error_code ec;
    if (fs::exists(dst, ec)) {
        error = "destination already exists: " + dst.u8string();
        return false;
    }
    std::vector<fs::path> dirs;
    std::vector<fs::path> files;
    if (!stdCollectPlainTree(src, dirs, files, error)) return false;
    if (!fs::create_directory(dst, ec)) {
        if (ec) {
            error = ec.message();
            return false;
        }
    }
    for (const fs::path& dir : dirs) {
        const fs::path rel = fs::relative(dir, src, ec);
        if (ec) {
            error = ec.message();
            return false;
        }
        if (rel.empty() || rel == ".") continue;
        fs::create_directories(dst / rel, ec);
        if (ec) {
            error = ec.message();
            return false;
        }
    }
    for (const fs::path& file : files) {
        const fs::path rel = fs::relative(file, src, ec);
        if (ec) {
            error = ec.message();
            return false;
        }
        const fs::path target = dst / rel;
        fs::create_directories(target.parent_path(), ec);
        if (ec) {
            error = ec.message();
            return false;
        }
        fs::copy_file(file, target, fs::copy_options::none, ec);
        if (ec) {
            error = ec.message();
            return false;
        }
    }
    return true;
}

}  // namespace

bool StdInstallerFs::exists(const fs::path& path) {
    std::error_code ec;
    fs::file_status st = fs::symlink_status(path, ec);
    if (ec) return false;
    return fs::exists(st) || fs::is_symlink(st);
}

bool StdInstallerFs::isLink(const fs::path& path) {
    std::error_code ec;
    fs::file_status st = fs::symlink_status(path, ec);
    if (!ec && fs::is_symlink(st)) return true;
    std::error_code linkEc;
    return stdIsLinkLike(path, linkEc);
}

bool StdInstallerFs::isDirectory(const fs::path& path) {
    std::error_code ec;
    fs::file_status st = fs::symlink_status(path, ec);
    if (ec || !fs::is_directory(st)) return false;
    std::error_code linkEc;
    return !stdIsLinkLike(path, linkEc);
}

bool StdInstallerFs::isRegularFile(const fs::path& path) {
    std::error_code ec;
    fs::file_status st = fs::symlink_status(path, ec);
    if (ec || !fs::is_regular_file(st)) return false;
    std::error_code linkEc;
    return !stdIsLinkLike(path, linkEc);
}

bool StdInstallerFs::listDirectory(const fs::path& path, std::vector<std::string>& names, std::string& error) {
    names.clear();
    error.clear();
    if (!isDirectory(path)) {
        error = "not a plain directory: " + path.u8string();
        return false;
    }
    std::error_code ec;
    fs::directory_iterator it(path, ec);
    if (ec) {
        error = ec.message();
        return false;
    }
    for (const auto& entry : it) names.push_back(entry.path().filename().u8string());
    return true;
}

bool StdInstallerFs::createDirectory(const fs::path& path, std::string& error) {
    error.clear();
    if (isDirectory(path)) return true;
    std::error_code ec;
    fs::create_directory(path, ec);
    if (ec) {
        error = ec.message();
        return false;
    }
    return true;
}

bool StdInstallerFs::copyFile(const fs::path& src, const fs::path& dst, std::string& error) {
    error.clear();
    if (!isRegularFile(src)) {
        error = "source is not a plain regular file: " + src.u8string();
        return false;
    }
    if (exists(dst)) {
        error = "destination already exists: " + dst.u8string();
        return false;
    }
    std::error_code ec;
    fs::copy_file(src, dst, fs::copy_options::none, ec);
    if (ec) {
        error = ec.message();
        std::error_code ignored;
        fs::remove(dst, ignored);
        return false;
    }
    return true;
}

bool StdInstallerFs::copyTree(const fs::path& src, const fs::path& dst, std::string& error) {
    error.clear();
    return stdCopyTreeImpl(src, dst, error);
}

bool StdInstallerFs::renamePath(const fs::path& src, const fs::path& dst, std::string& error) {
    error.clear();
    if (!exists(src)) {
        error = "source does not exist: " + src.u8string();
        return false;
    }
    if (exists(dst)) {
        error = "destination already exists: " + dst.u8string();
        return false;
    }
    std::error_code ec;
    fs::rename(src, dst, ec);
    if (ec) {
        error = ec.message();
        return false;
    }
    return true;
}

bool StdInstallerFs::replaceFile(const fs::path& tmpFile, const fs::path& dst, std::string& error) {
    error.clear();
    if (!isRegularFile(tmpFile)) {
        error = "temporary file is missing or not plain: " + tmpFile.u8string();
        return false;
    }
    if (exists(dst)) {
        if (isLink(dst) || !isRegularFile(dst)) {
            error = "destination is not a plain regular file";
            return false;
        }
    }
#ifdef _WIN32
    if (!MoveFileExW(tmpFile.c_str(), dst.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
        error = "MoveFileExW failed: win32 error " + std::to_string(GetLastError());
        return false;
    }
    return true;
#else
    if (::rename(tmpFile.c_str(), dst.c_str()) != 0) {
        error = std::string("rename failed: ") + std::strerror(errno);
        return false;
    }
    return true;
#endif
}

bool StdInstallerFs::removeTree(const fs::path& path, std::string& error) {
    error.clear();
    if (!exists(path)) return true;
    if (isLink(path)) {
        error = "refusing to remove link/reparse point: " + path.u8string();
        return false;
    }
    std::vector<fs::path> dirs;
    std::vector<fs::path> files;
    if (!stdCollectPlainTree(path, dirs, files, error)) return false;
    for (const fs::path& file : files) {
        std::error_code ec;
        fs::remove(file, ec);
        if (ec) {
            error = ec.message();
            return false;
        }
    }
    for (auto it = dirs.rbegin(); it != dirs.rend(); ++it) {
        std::error_code ec;
        fs::remove(*it, ec);
        if (ec) {
            error = ec.message();
            return false;
        }
    }
    return true;
}

bool StdInstallerFs::writeFile(const fs::path& path, const std::string& data, std::string& error) {
    error.clear();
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

bool StdInstallerFs::writeFileExclusive(const fs::path& path, const std::string& data, std::string& error) {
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

bool StdInstallerFs::readFileCapped(const fs::path& path, size_t maxBytes, std::string& out, std::string& error) {
    out.clear();
    error.clear();
    if (!isRegularFile(path)) {
        error = "not a plain regular file";
        return false;
    }
    std::error_code ec;
    std::uintmax_t size = fs::file_size(path, ec);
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
    out.resize(static_cast<size_t>(size));
    if (size > 0) {
        in.read(out.data(), static_cast<std::streamsize>(size));
        if (in.gcount() != static_cast<std::streamsize>(size)) {
            out.clear();
            error = "short read";
            return false;
        }
    }
    return true;
}

bool StdInstallerFs::hashFileSha256(const fs::path& path, uint64_t maxBytes, std::string& outHex,
                                    uint64_t& outSize, std::string& error) {
    outHex.clear();
    outSize = 0;
    error.clear();
    if (!isRegularFile(path)) {
        error = "not a plain regular file: " + path.u8string();
        return false;
    }
    std::error_code ec;
    std::uintmax_t size = fs::file_size(path, ec);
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
    xmusic::Sha256 hash;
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

bool StdInstallerFs::canonicalPath(const fs::path& path, fs::path& out, std::string& error) {
    error.clear();
    std::error_code ec;
    fs::path resolved = fs::weakly_canonical(path, ec);
    if (ec) {
        error = ec.message();
        return false;
    }
    out = resolved.lexically_normal();
    return true;
}

bool StdInstallerFs::acquireInstallLock(const fs::path& root, std::string& error) {
    error.clear();
    if (lockHeld_) {
        error = "installation lock already held";
        return false;
    }
    const fs::path lockPath = root / launcher::INSTALL_LOCK_NAME;
    std::error_code linkEc;
    if (stdIsLinkLike(lockPath, linkEc)) {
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

void StdInstallerFs::releaseInstallLock(const fs::path& root) {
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

bool StdInstallerFs::isLocked(const fs::path& path, std::string& error) {
    error.clear();
#ifdef _WIN32
    if (!exists(path)) return false;
    if (isDirectory(path)) {
        std::vector<std::string> names;
        if (!listDirectory(path, names, error)) return false;
        for (const std::string& name : names) {
            if (isLocked(childPath(path, name), error)) return true;
            if (!error.empty()) return false;
        }
        return false;
    }
    if (!isRegularFile(path)) return false;
    HANDLE handle = CreateFileW(path.c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_EXISTING,
                                FILE_ATTRIBUTE_NORMAL, nullptr);
    if (handle != INVALID_HANDLE_VALUE) {
        CloseHandle(handle);
        return false;
    }
    const DWORD err = GetLastError();
    if (err == ERROR_SHARING_VIOLATION || err == ERROR_LOCK_VIOLATION) return true;
    if (err == ERROR_ACCESS_DENIED) {
        HANDLE readHandle = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr,
                                        OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
        if (readHandle != INVALID_HANDLE_VALUE) {
            CloseHandle(readHandle);
            return false;
        }
        const DWORD readErr = GetLastError();
        if (readErr == ERROR_SHARING_VIOLATION || readErr == ERROR_LOCK_VIOLATION) return true;
    }
    error = "CreateFileW probe failed: win32 error " + std::to_string(static_cast<unsigned long>(err));
    return false;
#else
    (void)path;
    return false;
#endif
}

}  // namespace xmusic::installer
