// Windows entry point for the xMusic launcher (xMusic.exe).
//
// Prototype scope (Wave 5a): resolve the install root from this executable's directory, then delegate all
// state/rollback/launch decisions to the portable core (launcher_core.cpp). This file only supplies Win32
// implementations for filesystem access, atomic replacement, process creation and UTF-16 argument handling.
//
// Build: see CMakeLists.txt. No third-party dependencies; links only kernel32/user32/shell32.

#ifndef _WIN32
#error "launcher.cpp is the Windows-only entry point; build launcher_core.cpp and launcher_tests.cpp elsewhere."
#endif

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <windows.h>
#include <shellapi.h>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <filesystem>
#include <string>
#include <vector>

#include "launcher_core.h"

namespace {

using xmusic::launcher::DirEntry;
using xmusic::launcher::FileSystem;
using xmusic::launcher::ProcessRunner;
using xmusic::launcher::ProcessSpec;
using xmusic::launcher::ReadStatus;
using xmusic::launcher::LaunchOutcome;

std::string win32Error(DWORD code) { return "win32 error " + std::to_string(static_cast<unsigned long>(code)); }

std::string wideToUtf8(const wchar_t* value, int length = -1) {
    if (!value) return std::string();
    int needed = WideCharToMultiByte(CP_UTF8, 0, value, length, nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return std::string();
    std::string out(static_cast<size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, value, length, &out[0], needed, nullptr, nullptr);
    if (length == -1 && !out.empty() && out.back() == '\0') out.pop_back();
    return out;
}

std::wstring utf8ToWide(const std::string& value) {
    if (value.empty()) return std::wstring();
    int needed = MultiByteToWideChar(CP_UTF8, 0, value.c_str(), static_cast<int>(value.size()), nullptr, 0);
    if (needed <= 0) return std::wstring();
    std::wstring out(static_cast<size_t>(needed), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, value.c_str(), static_cast<int>(value.size()), &out[0], needed);
    return out;
}

bool hasReparsePoint(const std::filesystem::path& path, DWORD attributes) {
    (void)path;
    return (attributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0;
}

// Scans a tree before deletion so a link/reparse point anywhere inside aborts the operation without deleting
// anything. Returns exists=false for a missing root.
bool scanPlainTreeWin(const std::filesystem::path& path, bool& exists, std::string& error) {
    exists = false;
    error.clear();
    DWORD attrs = GetFileAttributesW(path.c_str());
    if (attrs == INVALID_FILE_ATTRIBUTES) {
        DWORD err = GetLastError();
        if (err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND) return true;
        error = win32Error(err);
        return false;
    }
    exists = true;
    if (hasReparsePoint(path, attrs)) {
        error = "refusing to remove link/reparse point";
        return false;
    }
    if ((attrs & FILE_ATTRIBUTE_DIRECTORY) == 0) return true;
    std::filesystem::path pattern = path / L"*";
    WIN32_FIND_DATAW data{};
    HANDLE handle = FindFirstFileW(pattern.c_str(), &data);
    if (handle == INVALID_HANDLE_VALUE) {
        DWORD err = GetLastError();
        if (err == ERROR_FILE_NOT_FOUND) return true;
        error = win32Error(err);
        return false;
    }
    bool ok = true;
    do {
        if (wcscmp(data.cFileName, L".") == 0 || wcscmp(data.cFileName, L"..") == 0) continue;
        std::filesystem::path child = path / data.cFileName;
        bool childExists = false;
        if (!scanPlainTreeWin(child, childExists, error)) {
            ok = false;
            break;
        }
    } while (FindNextFileW(handle, &data));
    if (ok) {
        DWORD last = GetLastError();
        if (last != ERROR_NO_MORE_FILES) {
            error = win32Error(last);
            ok = false;
        }
    }
    FindClose(handle);
    return ok;
}

bool deletePlainTreeWin(const std::filesystem::path& path, std::string& error) {
    DWORD attrs = GetFileAttributesW(path.c_str());
    if (attrs == INVALID_FILE_ATTRIBUTES) {
        DWORD err = GetLastError();
        if (err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND) return true;
        error = win32Error(err);
        return false;
    }
    if (hasReparsePoint(path, attrs)) {
        error = "refusing to remove link/reparse point";
        return false;
    }
    if ((attrs & FILE_ATTRIBUTE_DIRECTORY) == 0) {
        if (!DeleteFileW(path.c_str())) {
            error = win32Error(GetLastError());
            return false;
        }
        return true;
    }
    std::filesystem::path pattern = path / L"*";
    WIN32_FIND_DATAW data{};
    HANDLE handle = FindFirstFileW(pattern.c_str(), &data);
    if (handle == INVALID_HANDLE_VALUE) {
        DWORD err = GetLastError();
        if (err != ERROR_FILE_NOT_FOUND) {
            error = win32Error(err);
            return false;
        }
    } else {
        bool ok = true;
        do {
            if (wcscmp(data.cFileName, L".") == 0 || wcscmp(data.cFileName, L"..") == 0) continue;
            if (!deletePlainTreeWin(path / data.cFileName, error)) {
                ok = false;
                break;
            }
        } while (FindNextFileW(handle, &data));
        if (ok) {
            DWORD last = GetLastError();
            if (last != ERROR_NO_MORE_FILES) {
                error = win32Error(last);
                ok = false;
            }
        }
        FindClose(handle);
        if (!ok) return false;
    }
    if (!RemoveDirectoryW(path.c_str())) {
        error = win32Error(GetLastError());
        return false;
    }
    return true;
}

class Win32FileSystem final : public FileSystem {
public:
    bool isDirectory(const std::filesystem::path& path) override {
        DWORD attrs = GetFileAttributesW(path.c_str());
        if (attrs == INVALID_FILE_ATTRIBUTES) return false;
        return (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0 && !hasReparsePoint(path, attrs);
    }

    bool isRegularFile(const std::filesystem::path& path) override {
        DWORD attrs = GetFileAttributesW(path.c_str());
        if (attrs == INVALID_FILE_ATTRIBUTES) return false;
        return (attrs & FILE_ATTRIBUTE_DIRECTORY) == 0 && !hasReparsePoint(path, attrs);
    }

    ReadStatus readFileCapped(const std::filesystem::path& path, size_t maxBytes, std::string& out,
                              std::string& error) override {
        out.clear();
        error.clear();
        DWORD attrs = GetFileAttributesW(path.c_str());
        if (attrs == INVALID_FILE_ATTRIBUTES) {
            DWORD err = GetLastError();
            if (err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND || err == ERROR_INVALID_NAME) {
                return ReadStatus::NotFound;
            }
            error = win32Error(err);
            return ReadStatus::Error;
        }
        if ((attrs & FILE_ATTRIBUTE_DIRECTORY) != 0 || hasReparsePoint(path, attrs)) {
            error = "not a plain regular file";
            return ReadStatus::Error;
        }
        HANDLE handle = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                                    nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL | FILE_FLAG_SEQUENTIAL_SCAN, nullptr);
        if (handle == INVALID_HANDLE_VALUE) {
            DWORD err = GetLastError();
            if (err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND) return ReadStatus::NotFound;
            error = win32Error(err);
            return ReadStatus::Error;
        }
        LARGE_INTEGER size{};
        if (!GetFileSizeEx(handle, &size)) {
            error = win32Error(GetLastError());
            CloseHandle(handle);
            return ReadStatus::Error;
        }
        if (size.QuadPart < 0) {
            CloseHandle(handle);
            error = "negative file size";
            return ReadStatus::Error;
        }
        if (static_cast<unsigned long long>(size.QuadPart) > static_cast<unsigned long long>(maxBytes)) {
            CloseHandle(handle);
            return ReadStatus::TooLarge;
        }
        out.resize(static_cast<size_t>(size.QuadPart));
        size_t offset = 0;
        char buffer[8192];
        while (offset < out.size()) {
            DWORD chunk = static_cast<DWORD>(std::min<size_t>(sizeof(buffer), out.size() - offset));
            DWORD read = 0;
            if (!ReadFile(handle, buffer, chunk, &read, nullptr)) {
                error = win32Error(GetLastError());
                out.clear();
                CloseHandle(handle);
                return ReadStatus::Error;
            }
            if (read == 0) {
                error = "short read";
                out.clear();
                CloseHandle(handle);
                return ReadStatus::Error;
            }
            out.replace(offset, read, buffer, read);
            offset += read;
        }
        // Reject a file that grew after GetFileSizeEx instead of silently truncating it.
        char extra = 0;
        DWORD extraRead = 0;
        if (ReadFile(handle, &extra, 1, &extraRead, nullptr) && extraRead > 0) {
            out.clear();
            CloseHandle(handle);
            return ReadStatus::TooLarge;
        }
        CloseHandle(handle);
        return ReadStatus::Ok;
    }

    bool writeFile(const std::filesystem::path& path, const std::string& data, std::string& error) override {
        error.clear();
        HANDLE handle = CreateFileW(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS,
                                    FILE_ATTRIBUTE_NORMAL, nullptr);
        if (handle == INVALID_HANDLE_VALUE) {
            error = win32Error(GetLastError());
            return false;
        }
        size_t offset = 0;
        while (offset < data.size()) {
            DWORD chunk = static_cast<DWORD>(std::min<size_t>(data.size() - offset, 1u << 30));
            DWORD written = 0;
            if (!WriteFile(handle, data.data() + offset, chunk, &written, nullptr) || written != chunk) {
                error = win32Error(GetLastError());
                CloseHandle(handle);
                return false;
            }
            offset += written;
        }
        if (!FlushFileBuffers(handle)) {
            error = win32Error(GetLastError());
            CloseHandle(handle);
            return false;
        }
        if (!CloseHandle(handle)) {
            error = win32Error(GetLastError());
            return false;
        }
        return true;
    }

    bool atomicReplace(const std::filesystem::path& tmpPath, const std::filesystem::path& dstPath,
                       std::string& error) override {
        error.clear();
        if (!MoveFileExW(tmpPath.c_str(), dstPath.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
            error = "MoveFileExW failed: " + win32Error(GetLastError());
            return false;
        }
        return true;
    }

    bool removeFile(const std::filesystem::path& path, std::string& error) override {
        error.clear();
        if (DeleteFileW(path.c_str())) return true;
        DWORD err = GetLastError();
        if (err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND) return true;
        error = win32Error(err);
        return false;
    }

    bool listDirectory(const std::filesystem::path& path, std::vector<DirEntry>& out,
                       std::string& error) override {
        out.clear();
        error.clear();
        if (!isDirectory(path)) {
            error = "not a plain directory";
            return false;
        }
        std::filesystem::path pattern = path / L"*";
        WIN32_FIND_DATAW data{};
        HANDLE handle = FindFirstFileW(pattern.c_str(), &data);
        if (handle == INVALID_HANDLE_VALUE) {
            DWORD err = GetLastError();
            if (err == ERROR_FILE_NOT_FOUND) return true;  // empty directory
            error = win32Error(err);
            return false;
        }
        do {
            if (wcscmp(data.cFileName, L".") == 0 || wcscmp(data.cFileName, L"..") == 0) continue;
            DirEntry item;
            item.name = wideToUtf8(data.cFileName);
            const bool reparse = (data.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0;
            item.isLink = reparse;
            item.isDirectory = (data.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0 && !reparse;
            ULARGE_INTEGER ft;
            ft.LowPart = data.ftLastWriteTime.dwLowDateTime;
            ft.HighPart = data.ftLastWriteTime.dwHighDateTime;
            const unsigned long long epochDiff = 116444736000000000ULL;  // 1601 -> 1970 in 100ns ticks
            item.mtimeSeconds =
                ft.QuadPart >= epochDiff ? static_cast<int64_t>((ft.QuadPart - epochDiff) / 10000000ULL) : 0;
            out.push_back(item);
        } while (FindNextFileW(handle, &data));
        DWORD last = GetLastError();
        FindClose(handle);
        if (last != ERROR_NO_MORE_FILES) {
            error = win32Error(last);
            return false;
        }
        return true;
    }

    bool removeTree(const std::filesystem::path& path, std::string& error) override {
        error.clear();
        bool exists = false;
        if (!scanPlainTreeWin(path, exists, error)) return false;
        if (!exists) return true;
        return deletePlainTreeWin(path, error);
    }
};

// Standard Windows argv quoting so CreateProcessW receives the original argument vector unchanged.
std::wstring quoteWindowsArg(const std::wstring& arg) {
    if (arg.empty()) return L"\"\"";
    bool needsQuotes = false;
    for (wchar_t c : arg) {
        if (c == L' ' || c == L'\t' || c == L'"') {
            needsQuotes = true;
            break;
        }
    }
    if (!needsQuotes) return arg;
    std::wstring out;
    out.push_back(L'"');
    size_t backslashes = 0;
    for (wchar_t c : arg) {
        if (c == L'\\') {
            ++backslashes;
        } else if (c == L'"') {
            out.append(backslashes * 2 + 1, L'\\');
            out.push_back(L'"');
            backslashes = 0;
        } else {
            out.append(backslashes, L'\\');
            backslashes = 0;
            out.push_back(c);
        }
    }
    out.append(backslashes * 2, L'\\');
    out.push_back(L'"');
    return out;
}

class Win32ProcessRunner final : public ProcessRunner {
public:
    LaunchOutcome run(const ProcessSpec& spec) override {
        LaunchOutcome outcome;
        const std::wstring executable = spec.executable.wstring();
        std::wstring commandLine = quoteWindowsArg(executable);
        for (const std::string& arg : spec.args) {
            commandLine.push_back(L' ');
            commandLine += quoteWindowsArg(utf8ToWide(arg));
        }
        const std::wstring workingDirectory = spec.workingDirectory.wstring();
        std::vector<wchar_t> mutableCommand(commandLine.begin(), commandLine.end());
        mutableCommand.push_back(L'\0');

        STARTUPINFOW startup{};
        startup.cb = sizeof(startup);
        PROCESS_INFORMATION process{};
        if (!CreateProcessW(executable.c_str(), mutableCommand.data(), nullptr, nullptr, FALSE,
                            CREATE_UNICODE_ENVIRONMENT, nullptr, workingDirectory.c_str(), &startup, &process)) {
            outcome.launched = false;
            outcome.error = "CreateProcessW failed: " + win32Error(GetLastError());
            return outcome;
        }
        CloseHandle(process.hThread);
        DWORD wait = WaitForSingleObject(process.hProcess, INFINITE);
        DWORD exitCode = 1;
        if (wait == WAIT_OBJECT_0) {
            if (!GetExitCodeProcess(process.hProcess, &exitCode)) exitCode = 1;
        }
        CloseHandle(process.hProcess);
        outcome.launched = true;
        outcome.exitCode = static_cast<int>(exitCode);
        return outcome;
    }
};

std::filesystem::path executableDirectory() {
    std::wstring buffer(MAX_PATH, L'\0');
    for (;;) {
        DWORD length = GetModuleFileNameW(nullptr, &buffer[0], static_cast<DWORD>(buffer.size()));
        if (length == 0) return std::filesystem::path();
        if (static_cast<size_t>(length) < buffer.size()) {
            buffer.resize(static_cast<size_t>(length));
            return std::filesystem::path(buffer).parent_path();
        }
        if (buffer.size() >= 32768) return std::filesystem::path();
        buffer.resize(buffer.size() * 2);
    }
}

int64_t nowEpochSeconds() {
    using namespace std::chrono;
    return duration_cast<seconds>(system_clock::now().time_since_epoch()).count();
}

}  // namespace

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int) {
    int argc = 0;
    LPWSTR* argv = CommandLineToArgvW(GetCommandLineW(), &argc);
    if (!argv) return xmusic::launcher::kExitInstallLayout;
    std::vector<std::string> forwardedArgs;
    forwardedArgs.reserve(argc > 1 ? static_cast<size_t>(argc - 1) : 0);
    for (int i = 1; i < argc; ++i) forwardedArgs.push_back(wideToUtf8(argv[i]));
    LocalFree(argv);

    const std::filesystem::path root = executableDirectory();
    if (root.empty()) return xmusic::launcher::kExitInstallLayout;

    Win32FileSystem fs;
    Win32ProcessRunner runner;
    xmusic::launcher::LauncherDependencies deps{fs, runner, nowEpochSeconds()};
    xmusic::launcher::LaunchResult result = xmusic::launcher::runLauncher(root, forwardedArgs, deps);
    if (!result.error.empty()) {
        OutputDebugStringW(utf8ToWide("xMusic launcher: " + result.error + "\n").c_str());
    }
    return result.exitCode;
}
