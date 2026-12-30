#include "installer_core.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fstream>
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
#include <sys/stat.h>
#endif

#include "launcher_core.h"

namespace xmusic::installer {

namespace {

namespace fs = std::filesystem;

bool isAsciiDigitChar(char c) { return c >= '0' && c <= '9'; }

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
            if (a[ia] != b[ib]) return a[ia] < b[ib] ? -1 : 1;
            ++ia;
            ++ib;
        }
    }
    if (ia < a.size()) return 1;
    if (ib < b.size()) return -1;
    return 0;
}

std::string normalizeKey(const fs::path& path) {
    std::string key = path.lexically_normal().generic_string();
    while (key.size() > 1 && (key.back() == '/' || key.back() == '\\')) key.pop_back();
#ifdef _WIN32
    std::transform(key.begin(), key.end(), key.begin(),
                   [](unsigned char c) { return static_cast<char>(c >= 'A' && c <= 'Z' ? c - 'A' + 'a' : c); });
#endif
    return key;
}

bool isSameOrDescendant(const fs::path& candidate, const fs::path& tree) {
    const std::string c = normalizeKey(candidate);
    const std::string t = normalizeKey(tree);
    if (c == t) return true;
    return c.size() > t.size() && c.compare(0, t.size(), t) == 0 && c[t.size()] == '/';
}

bool endsWithTmp(const std::string& name) {
    if (name.size() < 4) return false;
    std::string suffix = name.substr(name.size() - 4);
    for (char& c : suffix) {
        if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A');
    }
    return suffix == ".TMP";
}

bool isStagingName(const std::string& name) {
    if (name.empty()) return false;
    return name.front() == '.' || endsWithTmp(name);
}

void safeRemove(InstallerFs& fs, const fs::path& path) {
    if (!fs.exists(path)) return;
    std::string ignored;
    fs.removeTree(path, ignored);
}

bool removeOwnedTemp(InstallerFs& fs, const fs::path& path, std::string& error) {
    if (!fs.exists(path)) return true;
    if (fs.isLink(path)) {
        error = "refusing to touch link/reparse point at " + path.generic_string();
        return false;
    }
    if (!fs.removeTree(path, error)) return false;
    return true;
}

bool validatePlainTree(InstallerFs& fs, const fs::path& path, std::string& error) {
    if (fs.isLink(path)) {
        error = "link/reparse point is not allowed: " + path.generic_string();
        return false;
    }
    if (fs.isRegularFile(path)) return true;
    if (!fs.isDirectory(path)) {
        error = "unsupported filesystem entry: " + path.generic_string();
        return false;
    }
    std::vector<std::string> names;
    if (!fs.listDirectory(path, names, error)) return false;
    for (const std::string& name : names) {
        if (!validatePlainTree(fs, path / name, error)) return false;
    }
    return true;
}

// Returns false on probe error; sets linkFound/lockedPath as appropriate.
bool scanTreeForLinksAndLocks(InstallerFs& fs, const fs::path& path, bool& linkFound, fs::path& lockedPath,
                              std::string& error) {
    linkFound = false;
    if (!fs.exists(path)) return true;
    if (fs.isLink(path)) {
        linkFound = true;
        error = "link/reparse point at " + path.generic_string();
        return true;
    }
    if (fs.isRegularFile(path)) {
        std::string lockError;
        if (fs.isLocked(path, lockError)) {
            lockedPath = path;
            return true;
        }
        if (!lockError.empty()) {
            error = "lock probe failed for " + path.generic_string() + ": " + lockError;
            return false;
        }
        return true;
    }
    if (!fs.isDirectory(path)) {
        error = "unsupported filesystem entry: " + path.generic_string();
        return false;
    }
    std::vector<std::string> names;
    if (!fs.listDirectory(path, names, error)) return false;
    for (const std::string& name : names) {
        if (!scanTreeForLinksAndLocks(fs, path / name, linkFound, lockedPath, error)) return false;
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
        error = label + " is in use (locked): " + locked.generic_string();
        return false;
    }
    return true;
}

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
    const fs::path versionDir = root / "versions" / version;
    if (!fs.isDirectory(versionDir)) {
        reason = "version directory missing";
        return false;
    }
    const fs::path appDir = versionDir / "app";
    if (!fs.isDirectory(appDir)) {
        reason = "app directory missing";
        return false;
    }
    const fs::path argFile = appDir / "jvmArgs.txt";
    if (!fs.isRegularFile(argFile)) {
        reason = "jvmArgs.txt missing";
        return false;
    }
    std::string content;
    std::string readError;
    if (!fs.readFileCapped(argFile, launcher::MAX_JVM_ARGS_BYTES, content, readError)) {
        reason = "cannot read jvmArgs.txt: " + readError;
        return false;
    }
    for (unsigned char c : content) {
        if (c != ' ' && c != '\t' && c != '\r' && c != '\n') {
            reason.clear();
            return true;
        }
    }
    reason = "jvmArgs.txt is empty";
    return false;
}

struct RootChange {
    std::string name;
    fs::path target;
    fs::path stage;
    fs::path backup;
    bool hadTarget = false;
    bool replaced = false;
};

// Restores our own backup entries when a previous install was interrupted mid-commit (target missing, backup
// present). Existing targets are kept; stale staging/backups are removed later by the normal cleanup.
bool recoverInterruptedCommit(InstallerFs& fs, const fs::path& root, const fs::path& versionsDir,
                              const std::string& version, const std::vector<std::string>& managedFiles,
                              std::string& error) {
    if (!fs.isDirectory(root)) return true;
    const fs::path runtimeDir = root / "runtime";
    const fs::path runtimeOld = root / ".xmusic-runtime.old.tmp";
    if (!fs.exists(runtimeDir) && fs.exists(runtimeOld)) {
        if (fs.isLink(runtimeOld) || !fs.isDirectory(runtimeOld)) {
            error = "interrupted-install runtime backup is not a plain directory";
            return false;
        }
        if (!fs.renamePath(runtimeOld, runtimeDir, error)) return false;
    }
    if (fs.isDirectory(versionsDir)) {
        const fs::path versionDir = versionsDir / version;
        const fs::path appOld = versionsDir / ("." + version + ".old.tmp");
        if (!fs.exists(versionDir) && fs.exists(appOld)) {
            if (fs.isLink(appOld) || !fs.isDirectory(appOld)) {
                error = "interrupted-install version backup is not a plain directory";
                return false;
            }
            if (!fs.renamePath(appOld, versionDir, error)) return false;
        }
    }
    for (const std::string& name : managedFiles) {
        const fs::path target = root / name;
        const fs::path backup = root / ("." + name + ".old.tmp");
        if (!fs.exists(target) && fs.exists(backup)) {
            if (fs.isLink(backup) || !fs.isRegularFile(backup)) {
                error = "interrupted-install backup is not a plain file: " + name;
                return false;
            }
            if (!fs.renamePath(backup, target, error)) return false;
        }
    }
    return true;
}

}  // namespace

InstallResult installRelease(InstallerFs& fs, const InstallRequest& request) {
    InstallResult result;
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
    if (!fs.isDirectory(source)) {
        result.error = "source image is not a plain directory";
        return result;
    }
    if (!fs.isRegularFile(source / "xMusic.exe")) {
        result.error = "source image is missing a plain xMusic.exe";
        return result;
    }
    if (!fs.isDirectory(source / "runtime") || !fs.isDirectory(source / "runtime" / "bin") ||
        !fs.isRegularFile(source / "runtime" / "bin" / "javaw.exe")) {
        result.error = "source image runtime/bin/javaw.exe is missing or not plain";
        return result;
    }
    const fs::path sourceApp = source / "versions" / version / "app";
    const fs::path sourceVersionDir = source / "versions" / version;
    if (!fs.isDirectory(sourceApp) || !fs.isDirectory(sourceVersionDir)) {
        result.error = "source image is missing versions/" + version + "/app";
        return result;
    }
    std::string validationError;
    {
        std::string args;
        std::string readError;
        if (!fs.readFileCapped(sourceApp / "jvmArgs.txt", launcher::MAX_JVM_ARGS_BYTES, args, readError)) {
            result.error = "source app jvmArgs.txt is missing or unreadable: " + readError;
            return result;
        }
        if (!launcher::validateJvmArgsText(args, validationError)) {
            result.error = "source app jvmArgs.txt is not relocatable: " + validationError;
            return result;
        }
    }
    if (!validatePlainTree(fs, source / "runtime", validationError) ||
        !validatePlainTree(fs, sourceVersionDir, validationError)) {
        result.error = "source image is invalid: " + validationError;
        return result;
    }
    static const char* kManagedFiles[] = {"xMusic.exe", "manifest.json", "xmusic.ico", "Uninstall xMusic.exe"};
    for (const char* name : kManagedFiles) {
        const fs::path path = source / name;
        if (!fs.exists(path)) continue;
        if (fs.isLink(path) || !fs.isRegularFile(path)) {
            result.error = std::string("source image file is not a plain regular file: ") + name;
            return result;
        }
    }

    // ---- Preflight existing install root without mutating unrelated data ----
    if (fs.exists(root)) {
        if (fs.isLink(root) || !fs.isDirectory(root)) {
            result.error = "install root exists but is not a plain directory";
            return result;
        }
        // Recover our own backup entries left behind by an interrupted commit before reading existing state.
        std::vector<std::string> managedNames;
        for (const char* name : kManagedFiles) managedNames.push_back(name);
        if (!recoverInterruptedCommit(fs, root, root / "versions", version, managedNames, validationError)) {
            result.error = "cannot recover interrupted install: " + validationError;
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
    const fs::path versionDir = versionsDir / version;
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
    for (const char* name : kManagedFiles) {
        const fs::path src = source / name;
        const fs::path target = root / name;
        if (!fs.exists(src)) continue;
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
        std::string raw;
        std::string readError;
        if (fs.readFileCapped(currentPath, launcher::MAX_CURRENT_JSON_BYTES, raw, readError)) {
            std::string parseError;
            existingStateParsed = launcher::parseCurrentJson(raw, existingState, parseError);
        }
    }

    // Determine rollback target / upgrade vs fresh activation.
    std::string previous;
    bool hadUsableExistingCurrent = false;
    if (existingCurrentPlain && existingStateParsed) {
        hadUsableExistingCurrent = true;
        if (existingState.version != version) {
            std::string reason;
            if (launcher::isSafeVersionName(existingState.version) &&
                installerCompleteVersion(fs, root, existingState.version, reason)) {
                previous = existingState.version;
            }
            result.upgraded = true;
        } else {
            // Reinstall of the selected version: keep the prior rollback target when still valid and distinct.
            if (launcher::isSafeVersionName(existingState.previous) && existingState.previous != version) {
                std::string reason;
                if (installerCompleteVersion(fs, root, existingState.previous, reason)) {
                    previous = existingState.previous;
                }
            }
        }
    } else {
        // Missing/corrupt state: preserve any existing complete version as rollback target (newest by version).
        std::string newest;
        if (fs.isDirectory(versionsDir)) {
            std::vector<std::string> names;
            std::string listError;
            if (fs.listDirectory(versionsDir, names, listError)) {
                for (const std::string& name : names) {
                    if (name == version || !launcher::isSafeVersionName(name)) continue;
                    std::string reason;
                    if (!installerCompleteVersion(fs, root, name, reason)) continue;
                    if (newest.empty() || compareVersionNames(name, newest) > 0) newest = name;
                }
            }
        }
        if (!newest.empty()) {
            previous = newest;
            result.upgraded = true;
        }
    }
    result.previousVersion = previous;
    result.freshInstall = !result.upgraded;

    // ---- Staging phase ----
    if (!fs.exists(root)) {
        if (!fs.createDirectory(root, validationError)) {
            result.error = "cannot create install root: " + validationError;
            return result;
        }
    }
    if (!fs.exists(versionsDir)) {
        if (!fs.createDirectory(versionsDir, validationError)) {
            result.error = "cannot create versions/: " + validationError;
            return result;
        }
    }

    const fs::path appStage = versionsDir / ("." + version + ".tmp");
    const fs::path appOld = versionsDir / ("." + version + ".old.tmp");
    const fs::path runtimeStage = root / ".xmusic-runtime.new.tmp";
    const fs::path runtimeOld = root / ".xmusic-runtime.old.tmp";
    const fs::path currentTmp = root / "current.json.tmp";
    std::vector<RootChange> rootChanges;
    for (const char* name : kManagedFiles) {
        if (!fs.exists(source / name)) continue;
        RootChange change;
        change.name = name;
        change.target = root / name;
        change.stage = root / ("." + std::string(name) + ".new.tmp");
        change.backup = root / ("." + std::string(name) + ".old.tmp");
        rootChanges.push_back(change);
    }

    auto cleanupStaging = [&]() {
        safeRemove(fs, appStage);
        safeRemove(fs, appOld);
        safeRemove(fs, runtimeStage);
        safeRemove(fs, runtimeOld);
        safeRemove(fs, currentTmp);
        for (const RootChange& change : rootChanges) {
            safeRemove(fs, change.stage);
            safeRemove(fs, change.backup);
        }
        // Leftover staging directories from earlier interrupted installs (plain dirs only, never links).
        if (fs.isDirectory(versionsDir)) {
            std::vector<std::string> names;
            std::string ignored;
            if (fs.listDirectory(versionsDir, names, ignored)) {
                for (const std::string& name : names) {
                    if (!isStagingName(name)) continue;
                    const fs::path path = versionsDir / name;
                    if (fs.isLink(path) || !fs.isDirectory(path)) continue;
                    safeRemove(fs, path);
                }
            }
        }
    };

    // Remove stale owned temporaries before staging (refuse to touch links).
    {
        std::vector<fs::path> stale = {appStage, appOld, runtimeStage, runtimeOld, currentTmp};
        for (const RootChange& change : rootChanges) {
            stale.push_back(change.stage);
            stale.push_back(change.backup);
        }
        for (const fs::path& path : stale) {
            if (!removeOwnedTemp(fs, path, validationError)) {
                result.error = "cannot clean stale temporary: " + validationError;
                return result;
            }
        }
        if (fs.isDirectory(versionsDir)) {
            std::vector<std::string> names;
            if (!fs.listDirectory(versionsDir, names, validationError)) {
                result.error = "cannot list versions/: " + validationError;
                return result;
            }
            for (const std::string& name : names) {
                if (!isStagingName(name)) continue;
                const fs::path path = versionsDir / name;
                if (fs.isLink(path) || !fs.isDirectory(path)) continue;
                if (!fs.removeTree(path, validationError)) {
                    result.error = "cannot clean stale staging directory: " + validationError;
                    return result;
                }
            }
        }
    }

    auto fail = [&](const std::string& message) {
        cleanupStaging();
        result.ok = false;
        result.error = message;
        return result;
    };

    if (!fs.copyTree(sourceVersionDir, appStage, validationError)) {
        return fail("cannot stage app image: " + validationError);
    }
    {
        const fs::path stagedArgFile = appStage / "app" / "jvmArgs.txt";
        std::string stagedArgs;
        std::string readError;
        if (!fs.readFileCapped(stagedArgFile, launcher::MAX_JVM_ARGS_BYTES, stagedArgs, readError)) {
            return fail("staged app jvmArgs.txt is unreadable: " + readError);
        }
        std::string argsError;
        if (!launcher::validateJvmArgsText(stagedArgs, argsError)) {
            return fail("staged app jvmArgs.txt is invalid: " + argsError);
        }
        if (!fs.isRegularFile(stagedArgFile)) {
            return fail("staged app jvmArgs.txt is not a plain regular file");
        }
    }
    if (!fs.copyTree(source / "runtime", runtimeStage, validationError)) {
        return fail("cannot stage runtime: " + validationError);
    }
    if (!fs.isRegularFile(runtimeStage / "bin" / "javaw.exe")) {
        return fail("staged runtime/bin/javaw.exe is missing");
    }
    for (RootChange& change : rootChanges) {
        if (!fs.copyFile(source / change.name, change.stage, validationError)) {
            return fail("cannot stage " + change.name + ": " + validationError);
        }
    }

    // ---- Commit phase with rollback ----
    bool hadVersion = fs.exists(versionDir);
    bool versionOldMoved = false;
    bool versionPromoted = false;
    bool hadRuntime = fs.exists(runtimeDir);
    bool runtimeOldMoved = false;
    bool runtimeSwapped = false;

    auto rollback = [&]() {
        // Undo root files first.
        for (auto it = rootChanges.rbegin(); it != rootChanges.rend(); ++it) {
            if (!it->replaced) continue;
            std::string ignored;
            if (it->hadTarget && fs.exists(it->backup)) {
                fs.replaceFile(it->backup, it->target, ignored);
            } else if (!it->hadTarget) {
                fs.removeTree(it->target, ignored);
            }
            it->replaced = false;
        }
        // Undo runtime swap.
        if (runtimeSwapped) {
            std::string ignored;
            fs.removeTree(runtimeDir, ignored);
            if (hadRuntime && fs.exists(runtimeOld)) fs.renamePath(runtimeOld, runtimeDir, ignored);
            runtimeSwapped = false;
        } else if (runtimeOldMoved) {
            std::string ignored;
            if (!fs.exists(runtimeDir) && fs.exists(runtimeOld)) fs.renamePath(runtimeOld, runtimeDir, ignored);
            runtimeOldMoved = false;
        }
        // Undo version promotion.
        if (versionPromoted) {
            std::string ignored;
            fs.removeTree(versionDir, ignored);
            if (hadVersion && fs.exists(appOld)) fs.renamePath(appOld, versionDir, ignored);
            versionPromoted = false;
        } else if (versionOldMoved) {
            std::string ignored;
            if (!fs.exists(versionDir) && fs.exists(appOld)) fs.renamePath(appOld, versionDir, ignored);
            versionOldMoved = false;
        }
    };

    if (hadVersion) {
        if (!fs.renamePath(versionDir, appOld, validationError)) {
            return fail("cannot move existing version aside: " + validationError);
        }
        versionOldMoved = true;
    }
    if (!fs.renamePath(appStage, versionDir, validationError)) {
        rollback();
        return fail("cannot promote staged app version: " + validationError);
    }
    versionPromoted = true;

    if (hadRuntime) {
        if (!fs.renamePath(runtimeDir, runtimeOld, validationError)) {
            rollback();
            return fail("cannot move existing runtime aside: " + validationError);
        }
        runtimeOldMoved = true;
    }
    if (!fs.renamePath(runtimeStage, runtimeDir, validationError)) {
        rollback();
        return fail("cannot promote staged runtime: " + validationError);
    }
    runtimeSwapped = true;

    for (RootChange& change : rootChanges) {
        change.hadTarget = fs.exists(change.target);
        if (change.hadTarget) {
            if (!fs.copyFile(change.target, change.backup, validationError)) {
                rollback();
                return fail("cannot back up " + change.name + ": " + validationError);
            }
        }
        if (!fs.replaceFile(change.stage, change.target, validationError)) {
            rollback();
            return fail("cannot replace " + change.name + ": " + validationError);
        }
        change.replaced = true;
    }

    launcher::CurrentState next;
    next.version = version;
    next.previous = previous;
    next.pending = !previous.empty();
    next.tries = 0;
    next.startedAt = previous.empty() ? request.nowSeconds : 0;
    next.rolledBackFrom.clear();
    const std::string serialized = launcher::serializeCurrentJson(next);
    if (!fs.writeFile(currentTmp, serialized, validationError)) {
        rollback();
        return fail("cannot write current.json.tmp: " + validationError);
    }
    if (!fs.replaceFile(currentTmp, currentPath, validationError)) {
        rollback();
        return fail("cannot activate current.json: " + validationError);
    }

    // ---- Success cleanup ----
    result.ok = true;
    result.runtimeReplaced = true;
    result.launcherReplaced = true;
    if (hadVersion) safeRemove(fs, appOld);
    if (hadRuntime) safeRemove(fs, runtimeOld);
    for (const RootChange& change : rootChanges) {
        safeRemove(fs, change.backup);
        safeRemove(fs, change.stage);
    }
    safeRemove(fs, currentTmp);
    cleanupStaging();

    // Prune only when we know a validated current+previous; otherwise preserve version dirs.
    if (hadUsableExistingCurrent || result.upgraded) {
        std::vector<std::string> names;
        std::string ignored;
        if (fs.listDirectory(versionsDir, names, ignored)) {
            for (const std::string& name : names) {
                if (name == version || name == previous) continue;
                if (!launcher::isSafeVersionName(name)) continue;
                const fs::path path = versionsDir / name;
                if (fs.isLink(path) || !fs.isDirectory(path)) continue;
                std::string reason;
                if (!installerCompleteVersion(fs, root, name, reason)) continue;
                if (fs.removeTree(path, ignored)) result.prunedVersions.push_back(name);
            }
        }
    }
    (void)hadUsableExistingCurrent;
    return result;
}

UninstallResult uninstallRelease(InstallerFs& fs, const UninstallRequest& request) {
    UninstallResult result;
    const fs::path& root = request.installRoot;
    if (root.empty()) {
        result.error = "install root is required";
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

    // Preflight wipe targets before deleting anything.
    std::vector<fs::path> wipeTargets;
    if (request.wipeUserData) {
        for (const fs::path& dir : request.userDataDirs) {
            if (dir.empty() || !dir.is_absolute() || dir == dir.root_path()) {
                result.error = "invalid user data wipe target: " + dir.generic_string();
                return result;
            }
            if (isSameOrDescendant(dir, root) || isSameOrDescendant(root, dir)) {
                result.error = "user data wipe target overlaps install root: " + dir.generic_string();
                return result;
            }
            if (!fs.exists(dir)) continue;
            if (fs.isLink(dir) || !fs.isDirectory(dir)) {
                result.error = "user data wipe target is not a plain directory: " + dir.generic_string();
                return result;
            }
            bool duplicate = false;
            for (const fs::path& existing : wipeTargets) {
                if (normalizeKey(existing) == normalizeKey(dir)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) wipeTargets.push_back(dir);
        }
    }

    static const char* kManagedFiles[] = {
        "xMusic.exe", "Uninstall xMusic.exe", "xmusic.ico", "manifest.json", "current.json", "current.json.tmp",
    };
    static const char* kManagedDirs[] = {"runtime", "versions"};

    // Preflight: refuse links anywhere inside managed entries and detect locked files before deleting anything.
    std::string preflightError;
    for (const char* name : kManagedFiles) {
        const fs::path path = root / name;
        if (!fs.exists(path)) continue;
        if (fs.isLink(path) || !fs.isRegularFile(path)) {
            result.error = std::string("managed entry is not a plain regular file: ") + name;
            return result;
        }
        std::string lockError;
        if (fs.isLocked(path, lockError)) {
            result.error = std::string("managed file is in use (locked): ") + name;
            return result;
        }
        if (!lockError.empty()) {
            result.error = std::string("lock probe failed for ") + name + ": " + lockError;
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
    for (const fs::path& dir : wipeTargets) {
        bool linkFound = false;
        fs::path locked;
        std::string scanError;
        if (!scanTreeForLinksAndLocks(fs, dir, linkFound, locked, scanError)) {
            result.error = "cannot inspect user data target: " + scanError;
            return result;
        }
        if (linkFound) {
            result.error = "user data target contains a link/reparse point: " + scanError;
            return result;
        }
        if (!locked.empty()) {
            result.error = "user data target is in use (locked): " + locked.generic_string();
            return result;
        }
    }

    // Remove managed entries, preserving unrelated files and user data by default.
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
            // Remove complete version directories and staging dirs; keep unrelated entries inside versions/.
            std::vector<std::string> names;
            std::string listError;
            if (!fs.listDirectory(path, names, listError)) {
                result.error = "cannot list versions/: " + listError;
                return result;
            }
            for (const std::string& entryName : names) {
                const fs::path entryPath = path / entryName;
                if (fs.isLink(entryPath)) continue;
                if (fs.isDirectory(entryPath)) {
                    const bool managed = isStagingName(entryName);
                    std::string reason;
                    if (!managed && !launcher::isSafeVersionName(entryName)) continue;
                    if (!managed && !installerCompleteVersion(fs, root, entryName, reason)) continue;
                    std::string removeError;
                    if (!fs.removeTree(entryPath, removeError)) {
                        result.error = "cannot remove versions/" + entryName + ": " + removeError;
                        return result;
                    }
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
            std::string removeError;
            if (!fs.removeTree(dir, removeError)) {
                result.error = "cannot wipe user data " + dir.generic_string() + ": " + removeError;
                return result;
            }
            result.wipedUserData.push_back(dir.generic_string());
        }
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
        error = "link/reparse point not allowed: " + path.generic_string();
        return false;
    }
    std::error_code linkEc;
    if (stdIsLinkLike(path, linkEc)) {
        error = "link/reparse point not allowed: " + path.generic_string();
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
    error = "unsupported entry: " + path.generic_string();
    return false;
}

bool stdCopyTreeImpl(const fs::path& src, const fs::path& dst, std::string& error) {
    std::error_code ec;
    if (fs::exists(dst, ec)) {
        error = "destination already exists: " + dst.generic_string();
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
        error = "not a plain directory: " + path.generic_string();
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
        error = "source is not a plain regular file: " + src.generic_string();
        return false;
    }
    if (exists(dst)) {
        error = "destination already exists: " + dst.generic_string();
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
        error = "source does not exist: " + src.generic_string();
        return false;
    }
    if (exists(dst)) {
        error = "destination already exists: " + dst.generic_string();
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
        error = "temporary file is missing or not plain: " + tmpFile.generic_string();
        return false;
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
        error = "refusing to remove link/reparse point: " + path.generic_string();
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

bool StdInstallerFs::isLocked(const fs::path& path, std::string& error) {
    error.clear();
#ifdef _WIN32
    if (!exists(path)) return false;
    if (isDirectory(path)) {
        std::vector<std::string> names;
        if (!listDirectory(path, names, error)) return false;
        for (const std::string& name : names) {
            if (isLocked(path / name, error)) return true;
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
        // Read-only files/directories can deny write access without being locked; probe read-only sharing.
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
