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
    virtual bool readFileCapped(const std::filesystem::path& path, size_t maxBytes, std::string& out,
                                std::string& error) = 0;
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
    bool readFileCapped(const std::filesystem::path& path, size_t maxBytes, std::string& out,
                        std::string& error) override;
    bool isLocked(const std::filesystem::path& path, std::string& error) override;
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
    bool launcherReplaced = false;
    std::string previousVersion;
    std::vector<std::string> prunedVersions;
    std::string error;
};

// Safe install/upgrade:
// - validates version name, source layout, relative jvmArgs.txt and rejects links in the source;
// - preflights locks before mutating existing files (xMusic.exe, runtime, same version, current.json);
// - stages app/runtime/launcher files under owned temporary names, then promotes with rollback;
// - fresh install writes current.json {version, previous="", pending=false}; upgrade keeps the previous complete
//   version and writes pending=true so the launcher verifies the new version and can roll back;
// - preserves unrelated files/directories and never follows links; repeated upgrades prune only old complete
//   safe-named versions outside {version, previous}; an interrupted/failed activation leaves old state intact.
InstallResult installRelease(InstallerFs& fs, const InstallRequest& request);

struct UninstallRequest {
    std::filesystem::path installRoot;
    bool wipeUserData = false;
    bool wipeConfirmed = false;  // must be true together with wipeUserData for any user data deletion
    std::vector<std::filesystem::path> userDataDirs;
};

struct UninstallResult {
    bool ok = false;
    std::vector<std::string> removedEntries;
    std::vector<std::string> wipedUserData;
    bool rootRemoved = false;
    std::string error;
};

// Safe uninstall: preflights locks and reserved wipe validation before deleting anything; removes only managed
// release entries (xMusic.exe, Uninstall xMusic.exe, xmusic.ico, runtime/, versions/, manifest.json,
// current.json[.tmp]), preserves unrelated files and all user data by default (wipe only when both
// wipeUserData and wipeConfirmed are explicitly true), and never follows links/reparse points.
UninstallResult uninstallRelease(InstallerFs& fs, const UninstallRequest& request);

}  // namespace xmusic::installer
