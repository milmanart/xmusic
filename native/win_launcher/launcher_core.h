// Portable core for the xMusic Windows launcher (Wave 5a prototype).
//
// Everything in this header/source is standard C++17 and has no Win32 dependency, so the state machine,
// current.json parser and launch orchestration can be built and tested on Linux as well as Windows. The
// Windows-only entry point (launcher.cpp) supplies Win32 FileSystem/ProcessRunner implementations and calls
// runLauncher().
#pragma once

#include <cstddef>
#include <cstdint>
#include <filesystem>
#include <string>
#include <vector>

namespace xmusic::launcher {

// Two launches of a pending version that are further apart than this are treated as separate failed attempts.
inline constexpr int64_t ATTEMPT_GAP_S = 120;
// A pending version is rolled back once the recorded attempt counter becomes greater than this value.
inline constexpr int MAX_TRIES_BEFORE_ROLLBACK = 2;

// Bounds for untrusted/on-disk files. current.json is tiny; jvmArgs.txt only contains JVM options/classpath.
inline constexpr size_t MAX_CURRENT_JSON_BYTES = 64 * 1024;
inline constexpr size_t MAX_JVM_ARGS_BYTES = 256 * 1024;
inline constexpr size_t MAX_MANIFEST_BYTES = 16 * 1024 * 1024;

// Installation ownership marker written by the installer and shipped in release images. Cleanup operations
// (confirmation pruning, uninstall) refuse roots whose marker is missing or does not match this exact content.
inline constexpr const char* INSTALL_MARKER_NAME = "xmusic-install.json";
inline constexpr const char* INSTALL_MARKER_CONTENT =
    "{\"schemaVersion\":1,\"product\":\"xMusic\",\"marker\":\"xmusic-install-v1\"}\n";
inline constexpr const char* INSTALL_LOCK_NAME = ".xmusic-install.lock";

// True only for directories owned by our transactions: ".<safeVersionName>.tmp" / ".<safeVersionName>.old.tmp".
// Generic dot directories or unrelated "*.tmp" directories are never classified as owned staging.
bool isOwnedVersionStagingName(const std::string& name);

// Exit codes returned by the launcher itself. A successfully spawned child's exit code is propagated verbatim
// (and can therefore coincide with these numbers).
enum ExitCode : int {
    kExitOk = 0,
    kExitInstallLayout = 2,        // runtime/bin/javaw.exe or install root is missing/invalid
    kExitNoLaunchableVersion = 3,  // no selected/recoverable complete version under versions/<v>/app
    kExitStateWriteFailed = 4,     // current.json could not be read or atomically persisted
    kExitProcessFailed = 5,        // CreateProcess/runner failed to start the JVM
};

// Schema of <install-root>/current.json. Empty strings represent absent string values (the parser also accepts
// JSON null and missing fields).
struct CurrentState {
    std::string version;
    std::string previous;
    bool pending = false;
    int tries = 0;
    int64_t startedAt = 0;
    std::string rolledBackFrom;
};

// A version name is a single safe path component (no separators, traversal, leading dot, trailing dot,
// Windows device names, or ".tmp" suffix). Staging directories such as ".<ver>.tmp" / "<ver>.tmp" are never
// accepted.
bool isSafeVersionName(const std::string& name);

// Tolerant of field order, unknown fields, missing optional fields, null strings, UTF-8 BOM, fractional
// started_at and trailing whitespace. Strict about JSON syntax, field types, size and numeric ranges.
bool parseCurrentJson(const std::string& text, CurrentState& out, std::string& error);

// Deterministic single-line JSON (all fields present, newline terminated).
std::string serializeCurrentJson(const CurrentState& state);

struct DirEntry {
    std::string name;
    bool isDirectory = false;
    bool isLink = false;  // symlink, Windows junction or any other reparse point
    int64_t mtimeSeconds = 0;
};

enum class ReadStatus { Ok, NotFound, TooLarge, Error };

// Minimal filesystem abstraction. Paths are native std::filesystem::path values. Implementations must reject
// links/reparse points for isDirectory/isRegularFile and must never follow a link when reading/writing state.
class FileSystem {
public:
    virtual ~FileSystem() = default;
    virtual bool isDirectory(const std::filesystem::path& path) = 0;
    virtual bool isRegularFile(const std::filesystem::path& path) = 0;
    virtual ReadStatus readFileCapped(const std::filesystem::path& path, size_t maxBytes, std::string& out,
                                      std::string& error) = 0;
    // Streaming SHA-256 and size for a plain regular file, failing when the file exceeds maxBytes.
    virtual bool hashFileSha256(const std::filesystem::path& path, uint64_t maxBytes, std::string& outHex,
                                uint64_t& outSize, std::string& error) = 0;
    virtual bool writeFile(const std::filesystem::path& path, const std::string& data, std::string& error) = 0;
    // Exclusively creates a new plain sibling file (CREATE_NEW / O_EXCL, rejecting links).
    virtual bool writeFileExclusive(const std::filesystem::path& path, const std::string& data,
                                    std::string& error) = 0;
    // Installation-scoped cross-process state lock (<root>/.xmusic-install.lock).
    virtual bool acquireInstallLock(const std::filesystem::path& root, std::string& error) = 0;
    virtual void releaseInstallLock(const std::filesystem::path& root) = 0;
    // Atomically replaces dstPath with tmpPath (same directory). On failure the old dstPath must remain intact.
    virtual bool atomicReplace(const std::filesystem::path& tmpPath, const std::filesystem::path& dstPath,
                               std::string& error) = 0;
    virtual bool removeFile(const std::filesystem::path& path, std::string& error) = 0;
    virtual bool listDirectory(const std::filesystem::path& path, std::vector<DirEntry>& out,
                               std::string& error) = 0;
    // Removes a plain directory tree post-order. Links/reparse points are never followed; if any entry inside
    // the tree is a link/reparse point the call fails and leaves the tree untouched.
    virtual bool removeTree(const std::filesystem::path& path, std::string& error) = 0;
};

// Cross-platform std::filesystem implementation used by tests and as a reference; atomicReplace uses POSIX
// rename() on POSIX and MoveFileExW(MOVEFILE_REPLACE_EXISTING) on Windows.
class StdFileSystem final : public FileSystem {
public:
    bool isDirectory(const std::filesystem::path& path) override;
    bool isRegularFile(const std::filesystem::path& path) override;
    ReadStatus readFileCapped(const std::filesystem::path& path, size_t maxBytes, std::string& out,
                              std::string& error) override;
    bool hashFileSha256(const std::filesystem::path& path, uint64_t maxBytes, std::string& outHex,
                        uint64_t& outSize, std::string& error) override;
    bool writeFile(const std::filesystem::path& path, const std::string& data, std::string& error) override;
    bool writeFileExclusive(const std::filesystem::path& path, const std::string& data,
                            std::string& error) override;
    bool acquireInstallLock(const std::filesystem::path& root, std::string& error) override;
    void releaseInstallLock(const std::filesystem::path& root) override;
    bool atomicReplace(const std::filesystem::path& tmpPath, const std::filesystem::path& dstPath,
                       std::string& error) override;
    bool removeFile(const std::filesystem::path& path, std::string& error) override;
    bool listDirectory(const std::filesystem::path& path, std::vector<DirEntry>& out,
                       std::string& error) override;
    bool removeTree(const std::filesystem::path& path, std::string& error) override;

private:
    bool lockHeld_ = false;
    std::filesystem::path lockPath_;
#ifdef _WIN32
    void* lockHandle_ = nullptr;
#else
    int lockFd_ = -1;
#endif
};

// Process invocation request. executable/workingDirectory are native paths; args are UTF-8 argv entries
// (argv[0] excluded), with the JVM argfile first and forwarded user arguments after it.
struct ProcessSpec {
    std::filesystem::path executable;
    std::vector<std::string> args;
    std::filesystem::path workingDirectory;
    // Launcher-provided installed identity exported to the child environment (UTF-8 values).
    std::filesystem::path installRoot;
    std::string launchVersion;
};

struct LaunchOutcome {
    bool launched = false;
    int exitCode = -1;
    std::string error;
};

class ProcessRunner {
public:
    virtual ~ProcessRunner() = default;
    virtual LaunchOutcome run(const ProcessSpec& spec) = 0;
};

struct LauncherDependencies {
    FileSystem& fs;
    ProcessRunner& runner;
    int64_t nowSeconds;
};

struct LaunchResult {
    int exitCode = kExitOk;
    std::string targetVersion;
    bool rolledBack = false;
    bool recovered = false;
    std::string error;
};

// Pure pending-attempt transition. Separated launches (`tries == 0`, missing/zero started_at, or more than
// ATTEMPT_GAP_S after the recorded start) increment `tries` and reset `started_at`; launches within the gap
// belong to the same attempt and leave the state untouched. When tries > 2 and previous is usable the state
// rolls back to `previous`, clears `previous`, writes `rolledBackFrom` and clears `pending`; when previous is
// not usable the launcher stays on the pending version and retries rollback on a later separated launch.
struct PendingDecision {
    bool rollback = false;
    bool rollbackUnavailable = false;
    bool stateChanged = false;
    CurrentState next;
};

PendingDecision decidePendingAttempt(const CurrentState& current, bool previousUsable, int64_t nowSeconds);

// Marker validation shared by launcher layout checks and cleanup operations.
bool validateInstallMarker(FileSystem& fs, const std::filesystem::path& root, std::string& error);

// True only when versions/<version>/app is a plain directory with valid relocatable jvmArgs.txt, a MainKt entry
// point, existing referenced classpath entries and native artifacts, plus matching manifest hashes when the
// root manifest describes this exact version. versions itself is a plain directory.
bool isCompleteVersion(FileSystem& fs, const std::filesystem::path& root, const std::string& version,
                       std::string& reason);

// Full launcher flow: validate layout, read/recover current.json, apply pending-attempt bookkeeping
// (persisting atomically before launching), select versions/<version>/app and invoke
// runtime/bin/javaw.exe @versions/<version>/app/jvmArgs.txt <forwardedArgs...> with the app directory as cwd.
LaunchResult runLauncher(const std::filesystem::path& installRoot,
                         const std::vector<std::string>& forwardedArgs, LauncherDependencies& deps);

// Validates the release jvmArgs.txt contract: non-empty, bounded, contains a classpath, and every path-bearing
// option (classpath entries, native resource dirs) is relative (no drive letters, UNC/absolute paths or `..`).
// Used by release layout validation and the installer; runLauncher itself stays permissive for dev staging.
bool validateJvmArgsText(const std::string& content, std::string& error);

// Structural install-layout validation for installers/release verification: runtime/bin/javaw.exe is a plain
// regular file, versions/ is a plain directory with at least one complete version, no links/reparse points directly
// under versions/, current.json (if present) parses and selects a complete safe version with relative jvmArgs, and
// the selected jvmArgs.txt carries only relative classpath/native paths. A missing current.json is allowed (fresh
// install image before state generation); validateInstallLayout reports it via currentJsonPresent=false.
struct LayoutValidation {
    bool ok = false;
    bool currentJsonPresent = false;
    bool currentJsonValid = false;
    std::string selectedVersion;
    std::vector<std::string> problems;
};

LayoutValidation validateInstallLayout(FileSystem& fs, const std::filesystem::path& root);

// App-side confirmation protocol (counterpart of confirmStarted() in packaging/windows/README.md):
// verifies current.json still selects runningVersion, atomically clears pending/tries (when changed), then prunes
// old plain versions under versions/ except {version, previous, runningVersion} plus stale .* / *.tmp staging
// directories. Links/reparse points and unrelated files/unsafe directory names are never touched. A missing,
// corrupt or mismatched current.json is reported honestly without rewriting state or pruning anything.
struct ConfirmStartedResult {
    bool ok = false;
    bool stateChanged = false;
    std::vector<std::string> removedVersions;
    std::vector<std::string> removedStaging;
    std::vector<std::string> keptVersions;
    std::string error;
};

ConfirmStartedResult confirmStarted(FileSystem& fs, const std::filesystem::path& root,
                                    const std::string& runningVersion, int64_t nowSeconds);

}  // namespace xmusic::launcher
