// Portable installer core for the xMusic Windows release layout (Wave 5a).
//
// Implements safe fresh install, upgrade, rollback on failed/interrupted activation and uninstall over an
// injected filesystem, so the transaction rules are testable on Linux and Windows without elevation. The
// filesystem must refuse to follow links/reparse points for the plain-entry predicates and tree operations.
#pragma once

#include <cstddef>
#include <cstdint>
#include <filesystem>
#include <string>
#include <vector>

namespace xmusic::installer {

// Persistent per-install transaction journal (removed after successful activation/cleanup).
inline constexpr const char* TRANSACTION_JOURNAL_NAME = ".xmusic-transaction.json";

class InstallerFs {
public:
    virtual ~InstallerFs() = default;
    // True when the path exists as any entry (including a link).
    virtual bool exists(const std::filesystem::path& path) = 0;
    // Plain directory / regular file predicates: return false for links/reparse points.
    virtual bool isDirectory(const std::filesystem::path& path) = 0;
    virtual bool isRegularFile(const std::filesystem::path& path) = 0;
    virtual bool isLink(const std::filesystem::path& path) = 0;
    virtual bool listDirectory(const std::filesystem::path& path, std::vector<std::string>& names,
                               std::string& error) = 0;
    virtual bool createDirectory(const std::filesystem::path& path, std::string& error) = 0;
    // Copies a plain file/tree. Destination must not exist (except parent directories). Links are rejected.
    virtual bool copyFile(const std::filesystem::path& src, const std::filesystem::path& dst, std::string& error) = 0;
    virtual bool copyTree(const std::filesystem::path& src, const std::filesystem::path& dst, std::string& error) = 0;
    // Renames a plain file/directory when dst does not exist; replaceFile atomically replaces an existing file.
    virtual bool renamePath(const std::filesystem::path& src, const std::filesystem::path& dst, std::string& error) = 0;
    virtual bool replaceFile(const std::filesystem::path& tmpFile, const std::filesystem::path& dst,
                             std::string& error) = 0;
    // Removes a plain file or plain directory tree without following links; fails atomically on links.
    virtual bool removeTree(const std::filesystem::path& path, std::string& error) = 0;
    virtual bool writeFile(const std::filesystem::path& path, const std::string& data, std::string& error) = 0;
    // Exclusively creates a new plain file (CREATE_NEW / O_EXCL, rejecting links).
    virtual bool writeFileExclusive(const std::filesystem::path& path, const std::string& data,
                                    std::string& error) = 0;
    virtual bool readFileCapped(const std::filesystem::path& path, size_t maxBytes, std::string& out,
                                std::string& error) = 0;
    virtual bool hashFileSha256(const std::filesystem::path& path, uint64_t maxBytes, std::string& outHex,
                                uint64_t& outSize, std::string& error) = 0;
    // Resolves links/junctions of existing ancestors (weakly canonical) for containment comparisons.
    virtual bool canonicalPath(const std::filesystem::path& path, std::filesystem::path& out, std::string& error) = 0;
    // Installation-scoped cross-process lock (<root>/.xmusic-install.lock).
    virtual bool acquireInstallLock(const std::filesystem::path& root, std::string& error) = 0;
    virtual void releaseInstallLock(const std::filesystem::path& root) = 0;
    // Reports true when the plain file (or any file in a directory tree) is held open by another process.
    virtual bool isLocked(const std::filesystem::path& path, std::string& error) = 0;
};

// Cross-platform std::filesystem implementation. Lock detection uses CreateFileW share-mode probing on
// Windows; POSIX has no equivalent mandatory lock probe and reports unlocked (tests inject locks via a fake).
class StdInstallerFs final : public InstallerFs {
public:
    bool exists(const std::filesystem::path& path) override;
    bool isDirectory(const std::filesystem::path& path) override;
    bool isRegularFile(const std::filesystem::path& path) override;
    bool isLink(const std::filesystem::path& path) override;
    bool listDirectory(const std::filesystem::path& path, std::vector<std::string>& names,
                       std::string& error) override;
    bool createDirectory(const std::filesystem::path& path, std::string& error) override;
    bool copyFile(const std::filesystem::path& src, const std::filesystem::path& dst, std::string& error) override;
    bool copyTree(const std::filesystem::path& src, const std::filesystem::path& dst, std::string& error) override;
    bool renamePath(const std::filesystem::path& src, const std::filesystem::path& dst, std::string& error) override;
    bool replaceFile(const std::filesystem::path& tmpFile, const std::filesystem::path& dst,
                     std::string& error) override;
    bool removeTree(const std::filesystem::path& path, std::string& error) override;
    bool writeFile(const std::filesystem::path& path, const std::string& data, std::string& error) override;
    bool writeFileExclusive(const std::filesystem::path& path, const std::string& data,
                            std::string& error) override;
    bool readFileCapped(const std::filesystem::path& path, size_t maxBytes, std::string& out,
                        std::string& error) override;
    bool hashFileSha256(const std::filesystem::path& path, uint64_t maxBytes, std::string& outHex,
                        uint64_t& outSize, std::string& error) override;
    bool canonicalPath(const std::filesystem::path& path, std::filesystem::path& out, std::string& error) override;
    bool acquireInstallLock(const std::filesystem::path& root, std::string& error) override;
    void releaseInstallLock(const std::filesystem::path& root) override;
    bool isLocked(const std::filesystem::path& path, std::string& error) override;

private:
    bool lockHeld_ = false;
    std::filesystem::path lockPath_;
#ifdef _WIN32
    void* lockHandle_ = nullptr;
#else
    int lockFd_ = -1;
#endif
};

struct InstallRequest {
    std::filesystem::path sourceImage;  // release image: xMusic.exe, runtime/, versions/<version>/app/
    std::filesystem::path installRoot;
    std::string version;
    int64_t nowSeconds = 0;
};

struct InstallResult {
    bool ok = false;
    bool freshInstall = false;
    bool upgraded = false;
    bool runtimeReplaced = false;
    bool runtimeKeptCompatible = false;
    bool launcherReplaced = false;
    std::string previousVersion;
    std::vector<std::string> prunedVersions;  // pruning is deferred to confirmation; always empty here
    std::string error;
};

// Safe install/upgrade:
// - validates version name, source release manifest/inventory/hashes, referenced jvmArgs artifacts/entry point,
//   and rejects links in the source; recovers any persisted interrupted transaction first (independent of the
//   newly requested version);
// - holds the installation-scoped cross-process lock; uses unique transaction-owned staging/backup names;
// - preserves the last confirmed version across pending upgrades (or refuses when none is usable), keeps a
//   compatible runtime (same manifest runtime sha256) untouched, and defers version pruning until confirmation;
// - persists a transaction journal and rolls back interrupted/failed promotions; failed-restoration backups are
//   retained together with the journal for a later recovery attempt.
InstallResult installRelease(InstallerFs& fs, const InstallRequest& request);

struct UninstallRequest {
    std::filesystem::path installRoot;
    bool wipeUserData = false;
    bool wipeConfirmed = false;  // must be true together with wipeUserData for any user data deletion
    std::vector<std::filesystem::path> userDataDirs;
    // Parent roots under which recognized xMusic profile directories (xMusic / xMusic-Unified) may be wiped.
    // Callers supply %LOCALAPPDATA%, %APPDATA% etc.; empty means no wipe target is recognized.
    std::vector<std::filesystem::path> allowedProfileRoots;
};

struct UninstallResult {
    bool ok = false;
    std::vector<std::string> removedEntries;
    std::vector<std::string> wipedUserData;
    bool rootRemoved = false;
    std::string error;
};

// Safe uninstall: requires a validated xMusic ownership marker, preflights links/locks and recognized wipe
// targets before deleting anything (canonicalized, protected/overlapping roots rejected), removes only managed
// release entries and validates versions before removing them, never classifies generic dot/".tmp" dirs as owned,
// and wipes user profile data only when both wipeUserData and wipeConfirmed are true.
UninstallResult uninstallRelease(InstallerFs& fs, const UninstallRequest& request);

}  // namespace xmusic::installer
