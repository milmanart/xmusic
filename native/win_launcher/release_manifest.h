// Strict parser/validator for the Wave 5a release manifest (packaging/windows/release-manifest.schema.json).
// Shared by the portable launcher and installer cores; no Win32 or third-party dependencies.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace xmusic::manifest {

struct FileEntry {
    std::string path;
    std::string sha256;
    uint64_t size = 0;
};

struct ReleaseManifest {
    int schemaVersion = 0;
    std::string kind;
    std::string version;
    std::string runtimePath;
    std::string runtimeEntrypoint;
    std::string runtimeSha256;
    std::string appPath;
    std::string appArgFile;
    std::vector<FileEntry> appFiles;
    std::string launcherPath;
    std::string launcherSha256;
    uint64_t launcherSize = 0;
    bool hasUninstaller = false;
    std::string uninstallerSha256;
    uint64_t uninstallerSize = 0;
    bool hasIcon = false;
    std::string iconSha256;
    uint64_t iconSize = 0;
    std::vector<FileEntry> files;
};

// Parses and schema-validates a manifest. Rejects null/non-object roots, wrong JSON types, duplicate paths
// (including case-insensitive duplicates), out-of-range sizes and unsafe archive paths.
bool parseReleaseManifest(const std::string& text, ReleaseManifest& out, std::string& error);

// Per-version manifest stored at versions/<version>/version-manifest.json: exact app/ file inventory (paths
// relative to app/) with sizes and SHA-256 hashes, so previous/rollback candidates can be hash-validated.
struct VersionManifest {
    int schemaVersion = 0;
    std::string version;
    std::vector<FileEntry> files;
};

bool parseVersionManifest(const std::string& text, VersionManifest& out, std::string& error);
std::string serializeVersionManifest(const VersionManifest& manifest);

// Validates app.files for [version]: non-empty, every path under versions/<version>/app/, no duplicate paths,
// argFile present, and sha256/size well-formed.
bool validateManifestAppEntries(const ReleaseManifest& manifest, const std::string& version, std::string& error);

// Safe archive path (forward slashes only, no absolute/drive/backslash, no empty/./.. segments, bounded).
bool isSafeArchivePath(const std::string& path);
bool isLowerHexSha256(const std::string& value);
bool safeVersionName(const std::string& name);

}  // namespace xmusic::manifest
