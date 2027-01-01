// Shipped Windows installer/uninstaller entry points (xMusicSetup.exe and Uninstall xMusic.exe).
//
// Production callers of the portable installer transaction core and of the desktop headless shell/migration
// commands. Supports install/upgrade, quiet uninstall, confirmed wipe, legacy migration flags, and self-removal
// via a copy outside the install root (a running executable cannot delete itself safely on Windows).
#ifndef _WIN32
#error "installer_main.cpp is Windows-only"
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
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

#include "installer_core.h"

namespace {

namespace fs = std::filesystem;

std::string wideToUtf8(const std::wstring& value) {
    if (value.empty()) return std::string();
    int needed = WideCharToMultiByte(CP_UTF8, 0, value.c_str(), static_cast<int>(value.size()), nullptr, 0, nullptr,
                                     nullptr);
    if (needed <= 0) return std::string();
    std::string out(static_cast<size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, value.c_str(), static_cast<int>(value.size()), &out[0], needed, nullptr, nullptr);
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

void printLine(const std::wstring& line) {
    HANDLE out = GetStdHandle(STD_ERROR_HANDLE);
    if (out == INVALID_HANDLE_VALUE || out == nullptr) return;
    DWORD mode = 0;
    if (!GetConsoleMode(out, &mode)) return;  // redirected/no console: still write bytes
    std::string utf8 = wideToUtf8(line) + "\n";
    DWORD written = 0;
    WriteFile(out, utf8.data(), static_cast<DWORD>(utf8.size()), &written, nullptr);
}

void printLineUtf8(const std::string& line) {
    HANDLE out = GetStdHandle(STD_ERROR_HANDLE);
    if (out == INVALID_HANDLE_VALUE || out == nullptr) return;
    std::string data = line + "\n";
    DWORD written = 0;
    WriteFile(out, data.data(), static_cast<DWORD>(data.size()), &written, nullptr);
}

std::wstring quoteWindowsArg(const std::wstring& arg) {
    if (arg.empty()) return L"\"\"";
    bool needsQuotes = arg.find_first_of(L" \t\"") != std::wstring::npos;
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

void inheritStdHandles(STARTUPINFOW& startup, std::vector<HANDLE>& duplicated) {
    auto duplicate = [&](DWORD which) -> HANDLE {
        HANDLE source = GetStdHandle(which);
        if (source == INVALID_HANDLE_VALUE || source == nullptr) return nullptr;
        HANDLE copy = nullptr;
        if (!DuplicateHandle(GetCurrentProcess(), source, GetCurrentProcess(), &copy, 0, TRUE, DUPLICATE_SAME_ACCESS)) {
            return nullptr;
        }
        duplicated.push_back(copy);
        return copy;
    };
    HANDLE in = duplicate(STD_INPUT_HANDLE);
    HANDLE out = duplicate(STD_OUTPUT_HANDLE);
    HANDLE err = duplicate(STD_ERROR_HANDLE);
    if (in != nullptr || out != nullptr || err != nullptr) {
        startup.dwFlags |= STARTF_USESTDHANDLES;
        startup.hStdInput = in;
        startup.hStdOutput = out;
        startup.hStdError = err;
    }
}

bool launchProcessDetached(const std::wstring& executable, const std::vector<std::wstring>& args,
                           const std::wstring& workingDirectory) {
    std::wstring commandLine = quoteWindowsArg(executable);
    for (const std::wstring& arg : args) {
        commandLine.push_back(L' ');
        commandLine += quoteWindowsArg(arg);
    }
    std::vector<wchar_t> mutableCommand(commandLine.begin(), commandLine.end());
    mutableCommand.push_back(L'\0');
    STARTUPINFOW startup{};
    startup.cb = sizeof(startup);
    PROCESS_INFORMATION process{};
    BOOL ok = CreateProcessW(executable.c_str(), mutableCommand.data(), nullptr, nullptr, FALSE,
                             CREATE_UNICODE_ENVIRONMENT, nullptr,
                             workingDirectory.empty() ? nullptr : workingDirectory.c_str(), &startup, &process);
    if (!ok) return false;
    CloseHandle(process.hThread);
    CloseHandle(process.hProcess);
    return true;
}

bool runProcess(const std::wstring& executable, const std::vector<std::wstring>& args,
                const std::wstring& workingDirectory, DWORD& exitCode) {
    std::wstring commandLine = quoteWindowsArg(executable);
    for (const std::wstring& arg : args) {
        commandLine.push_back(L' ');
        commandLine += quoteWindowsArg(arg);
    }
    std::vector<wchar_t> mutableCommand(commandLine.begin(), commandLine.end());
    mutableCommand.push_back(L'\0');
    STARTUPINFOW startup{};
    startup.cb = sizeof(startup);
    std::vector<HANDLE> duplicated;
    inheritStdHandles(startup, duplicated);
    PROCESS_INFORMATION process{};
    BOOL ok = CreateProcessW(executable.c_str(), mutableCommand.data(), nullptr, nullptr,
                             (!duplicated.empty()) ? TRUE : FALSE,
                             CREATE_UNICODE_ENVIRONMENT, nullptr,
                             workingDirectory.empty() ? nullptr : workingDirectory.c_str(), &startup, &process);
    for (HANDLE handle : duplicated) CloseHandle(handle);
    if (!ok) {
        exitCode = 1;
        return false;
    }
    CloseHandle(process.hThread);
    WaitForSingleObject(process.hProcess, INFINITE);
    DWORD code = 1;
    GetExitCodeProcess(process.hProcess, &code);
    CloseHandle(process.hProcess);
    exitCode = code;
    return true;
}

std::wstring executablePath() {
    std::wstring buffer(MAX_PATH, L'\0');
    for (;;) {
        DWORD length = GetModuleFileNameW(nullptr, &buffer[0], static_cast<DWORD>(buffer.size()));
        if (length == 0) return std::wstring();
        if (static_cast<size_t>(length) < buffer.size()) {
            buffer.resize(length);
            return buffer;
        }
        if (buffer.size() >= 32768) return std::wstring();
        buffer.resize(buffer.size() * 2);
    }
}

std::wstring lowerWide(std::wstring value) {
    for (wchar_t& c : value) {
        if (c >= L'A' && c <= L'Z') c = static_cast<wchar_t>(c - L'A' + L'a');
    }
    return value;
}

bool isPathInsideRoot(const fs::path& candidate, const fs::path& root) {
    std::error_code ec;
    fs::path c = fs::weakly_canonical(candidate, ec);
    if (ec) c = candidate.lexically_normal();
    ec.clear();
    fs::path r = fs::weakly_canonical(root, ec);
    if (ec) r = root.lexically_normal();
    std::wstring cs = lowerWide(c.wstring());
    std::wstring rs = lowerWide(r.wstring());
    while (rs.size() > 1 && (rs.back() == L'\\' || rs.back() == L'/')) rs.pop_back();
    if (cs == rs) return true;
    return cs.size() > rs.size() && cs.compare(0, rs.size(), rs) == 0 &&
           (cs[rs.size()] == L'\\' || cs[rs.size()] == L'/');
}

std::string shortFlagsFromWide(const std::wstring& raw) {
    if (raw.empty()) return "startmenu";
    return wideToUtf8(raw);
}

std::vector<std::string> splitShortcuts(const std::string& raw) {
    std::vector<std::string> out;
    size_t start = 0;
    for (size_t i = 0; i <= raw.size(); ++i) {
        if (i == raw.size() || raw[i] == ',') {
            std::string token = raw.substr(start, i - start);
            if (!token.empty()) out.push_back(token);
            start = i + 1;
        }
    }
    return out;
}

bool runJvmHook(const fs::path& root, const std::string& version, const std::vector<std::string>& appArgs) {
    const fs::path javaw = root / "runtime" / "bin" / "javaw.exe";
    const fs::path argFile = root / "versions" / fs::u8path(version) / "app" / "jvmArgs.txt";
    std::error_code ec;
    if (!fs::is_regular_file(javaw, ec) || !fs::is_regular_file(argFile, ec)) return false;
    std::vector<std::wstring> args;
    args.push_back(L"@" + argFile.wstring());
    for (const std::string& arg : appArgs) args.push_back(utf8ToWide(arg));
    DWORD exitCode = 1;
    if (!runProcess(javaw.wstring(), args, (argFile.parent_path()).wstring(), exitCode)) return false;
    return exitCode == 0;
}

bool readCurrentVersion(const fs::path& root, std::string& version) {
    std::error_code ec;
    const fs::path current = root / "current.json";
    std::ifstream in(current, std::ios::binary);
    if (!in) return false;
    std::string text((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    const std::string key = "\"version\":\"";
    size_t pos = text.find(key);
    if (pos == std::string::npos) return false;
    pos += key.size();
    size_t end = text.find('"', pos);
    if (end == std::string::npos) return false;
    version = text.substr(pos, end - pos);
    return !version.empty();
}

void scheduleSelfDelete(const fs::path& helperExe, const fs::path& helperDir) {
    std::wstring systemRoot = L"C:\\Windows";
    wchar_t buffer[MAX_PATH];
    if (GetWindowsDirectoryW(buffer, MAX_PATH) > 0) systemRoot = buffer;
    const std::wstring cmdExe = systemRoot + L"\\System32\\cmd.exe";
    std::wstring command = L"\"" + cmdExe + L"\" /d /s /c \"ping -n 3 127.0.0.1 >nul & del /f /q \"" +
                           helperExe.wstring() + L"\" & rmdir \"" + helperDir.wstring() + L"\"\"";
    std::vector<wchar_t> mutableCommand(command.begin(), command.end());
    mutableCommand.push_back(L'\0');
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.dwFlags |= STARTF_USESHOWWINDOW;
    si.wShowWindow = SW_HIDE;
    PROCESS_INFORMATION pi{};
    if (CreateProcessW(cmdExe.c_str(), mutableCommand.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr,
                       nullptr, &si, &pi)) {
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
    } else {
        MoveFileExW(helperExe.c_str(), nullptr, MOVEFILE_DELAY_UNTIL_REBOOT);
        MoveFileExW(helperDir.c_str(), nullptr, MOVEFILE_DELAY_UNTIL_REBOOT);
    }
}

void collectProfileRoots(std::vector<fs::path>& roots) {
    const wchar_t* names[] = {L"LOCALAPPDATA", L"APPDATA"};
    for (const wchar_t* name : names) {
        DWORD length = GetEnvironmentVariableW(name, nullptr, 0);
        if (length > 0) {
            std::wstring value(length, L'\0');
            DWORD got = GetEnvironmentVariableW(name, &value[0], length);
            if (got > 0 && got < length) {
                value.resize(got);
                roots.push_back(fs::path(value));
            }
        }
    }
}


std::wstring quotePowerShell(const std::wstring& value) {
    std::wstring out = L"'";
    for (wchar_t c : value) {
        if (c == L'\'') out += L"''";
        else out.push_back(c);
    }
    out.push_back(L'\'');
    return out;
}

bool findEmbeddedPayload(const std::wstring& selfPath, uint64_t& offset, uint64_t& length) {
    std::ifstream in(fs::path(selfPath), std::ios::binary | std::ios::ate);
    if (!in) return false;
    const std::streamoff end = in.tellg();
    if (end < 16) return false;
    in.seekg(end - 16);
    char trailer[16] = {};
    if (!in.read(trailer, 16)) return false;
    static const char magic[8] = {'X', 'M', 'S', 'E', 'L', 'F', '0', '1'};
    if (std::memcmp(trailer + 8, magic, 8) != 0) return false;
    uint64_t len = 0;
    for (int i = 7; i >= 0; --i) len = (len << 8) | static_cast<unsigned char>(trailer[i]);
    if (len == 0 || len > static_cast<uint64_t>(end) - 16) return false;
    offset = static_cast<uint64_t>(end) - 16 - len;
    length = len;
    return true;
}

bool copyEmbeddedPayload(const std::wstring& selfPath, uint64_t offset, uint64_t length, const fs::path& outZip,
                         std::string& error) {
    std::ifstream src(fs::path(selfPath), std::ios::binary);
    if (!src) {
        error = "cannot open installer executable";
        return false;
    }
    src.seekg(static_cast<std::streamoff>(offset));
    std::ofstream dst(outZip, std::ios::binary | std::ios::trunc);
    if (!src || !dst) {
        error = "cannot create temporary payload file";
        return false;
    }
    char buffer[65536];
    uint64_t remaining = length;
    while (remaining > 0) {
        const std::streamsize want = static_cast<std::streamsize>(remaining < sizeof(buffer) ? remaining : sizeof(buffer));
        src.read(buffer, want);
        const std::streamsize got = src.gcount();
        if (got <= 0) {
            error = "cannot read embedded payload";
            return false;
        }
        dst.write(buffer, got);
        if (!dst) {
            error = "cannot write temporary payload file";
            return false;
        }
        remaining -= static_cast<uint64_t>(got);
    }
    dst.flush();
    if (!dst) {
        error = "cannot flush temporary payload file";
        return false;
    }
    return true;
}

bool extractZipPayload(const fs::path& zipPath, const fs::path& destDir, std::string& error) {
    wchar_t systemDir[MAX_PATH];
    const DWORD systemLen = GetSystemDirectoryW(systemDir, MAX_PATH);
    if (systemLen == 0 || systemLen >= MAX_PATH) {
        error = "cannot locate Windows system directory";
        return false;
    }
    const fs::path systemRoot(std::wstring(systemDir, systemLen));
    std::error_code ec;
    const fs::path tar = systemRoot / L"tar.exe";
    if (fs::is_regular_file(tar, ec)) {
        DWORD exitCode = 1;
        if (runProcess(tar.wstring(), {L"-xf", zipPath.wstring(), L"-C", destDir.wstring()}, destDir.wstring(),
                       exitCode) && exitCode == 0) {
            return true;
        }
    }
    const fs::path powershell = systemRoot / L"WindowsPowerShell" / L"v1.0" / L"powershell.exe";
    if (!fs::is_regular_file(powershell, ec)) {
        error = "cannot extract installer payload (tar and PowerShell unavailable)";
        return false;
    }
    const std::wstring command = L"Expand-Archive -LiteralPath " + quotePowerShell(zipPath.wstring()) +
                                 L" -DestinationPath " + quotePowerShell(destDir.wstring()) + L" -Force";
    DWORD exitCode = 1;
    if (!runProcess(powershell.wstring(),
                    {L"-NoProfile", L"-NonInteractive", L"-ExecutionPolicy", L"Bypass", L"-Command", command},
                    destDir.wstring(), exitCode) || exitCode != 0) {
        error = "cannot extract embedded installer payload";
        return false;
    }
    return true;
}

bool performInstall(const fs::path& sourceImageIn, const fs::path& installRootIn, const std::string& version,
                    const std::string& shortcutsRaw, const fs::path& legacySourceIn, const fs::path& profileDirIn,
                    bool consent, bool wipeLegacy, bool confirmWipeLegacy, const std::string& backupId,
                    std::string& error) {
    const fs::path sourceImage = fs::absolute(sourceImageIn).lexically_normal();
    const fs::path installRoot = fs::absolute(installRootIn).lexically_normal();
    fs::path legacySource;
    fs::path profileDir;
    if (!legacySourceIn.empty()) legacySource = fs::absolute(legacySourceIn).lexically_normal();
    if (!profileDirIn.empty()) profileDir = fs::absolute(profileDirIn).lexically_normal();
    xmusic::installer::StdInstallerFs fs;
    xmusic::installer::InstallRequest request;
    request.sourceImage = sourceImage;
    request.installRoot = installRoot;
    request.version = version;
    request.nowSeconds = static_cast<int64_t>(
        std::chrono::duration_cast<std::chrono::seconds>(std::chrono::system_clock::now().time_since_epoch())
            .count());
    xmusic::installer::InstallResult result = xmusic::installer::installRelease(fs, request);
    if (!result.ok) {
        error = "install failed: " + result.error;
        return false;
    }
    std::vector<std::string> hookArgs = {"--xmusic-install-hooks", wideToUtf8(installRoot.wstring()), version,
                                         "--shortcuts", shortcutsRaw};
    if (!runJvmHook(installRoot, version, hookArgs)) {
        error = "install: shell registration/shortcut hook failed";
        return false;
    }
    if (!legacySource.empty()) {
        std::vector<std::string> migrateArgs = {"--xmusic-migrate-legacy",
                                                wideToUtf8(legacySource.wstring()),
                                                wideToUtf8(profileDir.wstring())};
        if (consent) migrateArgs.push_back("--consent");
        if (wipeLegacy) migrateArgs.push_back("--wipe");
        if (confirmWipeLegacy) migrateArgs.push_back("--confirm-wipe");
        if (!backupId.empty()) {
            migrateArgs.push_back("--backup-id");
            migrateArgs.push_back(backupId);
        }
        if (!runJvmHook(installRoot, version, migrateArgs)) {
            error = "install: legacy migration hook failed";
            return false;
        }
    }
    return true;
}

void showSetupError(const std::string& message) {
    printLineUtf8(message);
    const std::wstring wide = utf8ToWide(message);
    MessageBoxW(nullptr, wide.c_str(), L"xMusic Setup", MB_OK | MB_ICONERROR);
}

std::wstring defaultInstallRoot() {
    wchar_t localAppData[MAX_PATH];
    const DWORD len = GetEnvironmentVariableW(L"LOCALAPPDATA", localAppData, MAX_PATH);
    if (len > 0 && len < MAX_PATH) {
        return (fs::path(std::wstring(localAppData, len)) / L"Programs" / L"xMusic").wstring();
    }
    wchar_t userProfile[MAX_PATH];
    const DWORD plen = GetEnvironmentVariableW(L"USERPROFILE", userProfile, MAX_PATH);
    if (plen > 0 && plen < MAX_PATH) {
        return (fs::path(std::wstring(userProfile, plen)) / L"AppData" / L"Local" / L"Programs" / L"xMusic")
            .wstring();
    }
    return std::wstring();
}

}  // namespace

int wmain(int argc, wchar_t** argv) {
    std::vector<std::wstring> args;
    for (int i = 1; i < argc; ++i) args.emplace_back(argv[i]);
    std::string mode;
    if (args.empty()) {
        const std::wstring self = lowerWide(executablePath());
        if (self.find(L"uninstall") != std::wstring::npos) mode = "uninstall";
    }

    fs::path installRoot;
    fs::path sourceImage;
    fs::path profileDir;
    fs::path legacySource;
    std::string version;
    std::string shortcutsRaw = "startmenu";
    bool shortcutsSpecified = false;
    bool quiet = false;
    bool wipe = false;
    bool confirmWipe = false;
    bool consent = false;
    bool wipeLegacy = false;
    bool confirmWipeLegacy = false;
    bool uninstallWorker = false;
    bool noLaunch = false;
    DWORD parentPid = 0;
    std::string backupId;
    std::vector<fs::path> userDataDirs;

    for (size_t i = 0; i < args.size(); ++i) {
        const std::wstring& arg = args[i];
        auto needValue = [&](const wchar_t* name) -> bool {
            if (i + 1 >= args.size()) {
                printLine(std::wstring(L"missing value for ") + name);
                return false;
            }
            ++i;
            return true;
        };
        if (arg == L"--install") {
            mode = "install";
            if (!needValue(L"--install")) return 2;
            sourceImage = fs::path(args[i]).lexically_normal();
        } else if (arg == L"--uninstall") {
            mode = "uninstall";
        } else if (arg == L"--uninstall-worker") {
            mode = "uninstall";
            uninstallWorker = true;
        } else if (arg == L"--root") {
            if (!needValue(L"--root")) return 2;
            installRoot = fs::path(args[i]).lexically_normal();
        } else if (arg == L"--version") {
            if (!needValue(L"--version")) return 2;
            version = wideToUtf8(args[i]);
        } else if (arg == L"--shortcuts") {
            if (!needValue(L"--shortcuts")) return 2;
            shortcutsRaw = wideToUtf8(args[i]);
            shortcutsSpecified = true;
        } else if (arg == L"--quiet") {
            quiet = true;
        } else if (arg == L"--no-launch") {
            noLaunch = true;
        } else if (arg == L"--wipe") {
            wipe = true;
        } else if (arg == L"--confirm-wipe") {
            confirmWipe = true;
        } else if (arg == L"--user-data") {
            if (!needValue(L"--user-data")) return 2;
            userDataDirs.push_back(fs::path(args[i]).lexically_normal());
        } else if (arg == L"--migrate-legacy") {
            if (!needValue(L"--migrate-legacy")) return 2;
            legacySource = fs::path(args[i]).lexically_normal();
        } else if (arg == L"--profile") {
            if (!needValue(L"--profile")) return 2;
            profileDir = fs::path(args[i]).lexically_normal();
        } else if (arg == L"--consent") {
            consent = true;
        } else if (arg == L"--wipe-legacy") {
            wipeLegacy = true;
        } else if (arg == L"--confirm-wipe-legacy") {
            confirmWipeLegacy = true;
        } else if (arg == L"--backup-id") {
            if (!needValue(L"--backup-id")) return 2;
            backupId = wideToUtf8(args[i]);
        } else if (arg == L"--parent-pid") {
            if (!needValue(L"--parent-pid")) return 2;
            parentPid = static_cast<DWORD>(_wtoi(args[i].c_str()));
        } else if (arg == L"--help" || arg == L"-h") {
            printLine(L"xMusicSetup.exe --install <image> --root <dir> --version <ver> [--shortcuts list]");
            printLine(L"Uninstall xMusic.exe --uninstall --quiet --root <dir> [--wipe --confirm-wipe --user-data <dir>]");
            return 0;
        } else {
            printLine(L"unknown argument: " + arg);
            return 2;
        }
    }

    if (mode == "install") {
        if (sourceImage.empty() || installRoot.empty() || version.empty()) {
            printLineUtf8("install: --install, --root and --version are required");
            return 2;
        }
        std::string error;
        if (!performInstall(sourceImage, installRoot, version, shortcutsRaw, legacySource, profileDir, consent,
                            wipeLegacy, confirmWipeLegacy, backupId, error)) {
            printLineUtf8(error);
            return 1;
        }
        printLineUtf8("install: ok version=" + version);
        return 0;
    }

    if (mode.empty()) {
        uint64_t payloadOffset = 0;
        uint64_t payloadLength = 0;
        const std::wstring selfPath = executablePath();
        if (!findEmbeddedPayload(selfPath, payloadOffset, payloadLength)) {
            printLine(L"usage: xMusicSetup.exe --install <image> --root <dir> --version <ver> [--shortcuts list] [--migrate-legacy <src> --profile <dir> --consent [--wipe-legacy --confirm-wipe]]");
            printLine(L"       xMusicSetup.exe --uninstall --root <dir> [--quiet] [--wipe --confirm-wipe] [--user-data <dir>]... [--shortcuts list]");
            return 2;
        }
        fs::path resolvedRoot = installRoot;
        if (resolvedRoot.empty()) {
            const std::wstring defaultRoot = defaultInstallRoot();
            if (defaultRoot.empty()) {
                showSetupError("xMusic Setup: cannot resolve LOCALAPPDATA for the default install directory");
                return 1;
            }
            resolvedRoot = fs::path(defaultRoot);
        }
        wchar_t tempBuffer[MAX_PATH];
        const DWORD tempLen = GetTempPathW(MAX_PATH, tempBuffer);
        if (tempLen == 0 || tempLen >= MAX_PATH) {
            showSetupError("xMusic Setup: cannot resolve temporary directory");
            return 1;
        }
        const auto tick = std::chrono::duration_cast<std::chrono::milliseconds>(
                              std::chrono::steady_clock::now().time_since_epoch())
                              .count();
        const fs::path workDir = fs::path(std::wstring(tempBuffer, tempLen)) /
                                 (L"xMusicSetup-" + std::to_wstring(GetCurrentProcessId()) + L"-" +
                                  std::to_wstring(tick));
        std::error_code ec;
        fs::create_directories(workDir, ec);
        struct Cleanup {
            fs::path path;
            ~Cleanup() {
                std::error_code ignore;
                if (!path.empty()) fs::remove_all(path, ignore);
            }
        } cleanup{workDir};
        if (ec) {
            showSetupError("xMusic Setup: cannot create temporary directory");
            return 1;
        }
        const fs::path zipPath = workDir / L"payload.zip";
        const fs::path imageDir = workDir / L"image";
        fs::create_directories(imageDir, ec);
        std::string error;
        if (ec || !copyEmbeddedPayload(selfPath, payloadOffset, payloadLength, zipPath, error) ||
            !extractZipPayload(zipPath, imageDir, error)) {
            showSetupError("xMusic Setup: " + (error.empty() ? std::string("cannot extract payload") : error));
            return 1;
        }
        std::string extractedVersion;
        if (!readCurrentVersion(imageDir, extractedVersion)) {
            showSetupError("xMusic Setup: embedded release has no valid current.json");
            return 1;
        }
        const std::string selectedVersion = version.empty() ? extractedVersion : version;
        if (!performInstall(imageDir, resolvedRoot, selectedVersion, shortcutsRaw, legacySource, profileDir, consent,
                            wipeLegacy, confirmWipeLegacy, backupId, error)) {
            showSetupError("xMusic Setup: " + error);
            return 1;
        }
        printLineUtf8("install: ok version=" + selectedVersion);
        if (!noLaunch) {
            const fs::path launcher = fs::absolute(resolvedRoot).lexically_normal() / L"xMusic.exe";
            if (!launchProcessDetached(launcher.wstring(), {}, fs::absolute(resolvedRoot).lexically_normal().wstring())) {
                printLineUtf8("install: application installed, but automatic launch failed");
            }
        }
        return 0;
    }

    if (mode == "uninstall") {
        const std::wstring selfExe = executablePath();
        if (installRoot.empty() && !selfExe.empty()) {
            installRoot = fs::path(selfExe).parent_path().lexically_normal();
        }
        if (installRoot.empty()) {
            printLineUtf8("uninstall: --root is required");
            return 2;
        }
        installRoot = fs::absolute(installRoot).lexically_normal();
        if (!shortcutsSpecified) shortcutsRaw = "desktop,startmenu";
        if (!uninstallWorker && !selfExe.empty() && isPathInsideRoot(fs::path(selfExe), installRoot)) {
            // Self-removal: copy the uninstaller outside the install root, let it wait for this process to exit,
            // then remove the install root (including this running executable) and clean itself up.
            wchar_t tempBuffer[MAX_PATH];
            DWORD tempLen = GetTempPathW(MAX_PATH, tempBuffer);
            if (tempLen == 0 || tempLen >= MAX_PATH) {
                printLineUtf8("uninstall: cannot resolve temp directory for self-removal");
                return 1;
            }
            const auto tick = std::chrono::duration_cast<std::chrono::milliseconds>(
                                  std::chrono::steady_clock::now().time_since_epoch())
                                  .count();
            fs::path helperDir = fs::path(std::wstring(tempBuffer, tempLen)) /
                                 (L"xMusic-uninstall-" + std::to_wstring(GetCurrentProcessId()) + L"-" +
                                  std::to_wstring(tick));
            std::error_code ec;
            fs::create_directories(helperDir, ec);
            if (ec) {
                printLineUtf8("uninstall: cannot create temporary self-removal directory");
                return 1;
            }
            const fs::path helperExe = helperDir / L"xMusic-uninstall-helper.exe";
            if (!CopyFileW(selfExe.c_str(), helperExe.c_str(), TRUE)) {
                fs::remove_all(helperDir, ec);
                printLineUtf8("uninstall: cannot copy self-removal helper");
                return 1;
            }
            std::vector<std::wstring> helperArgs = {
                L"--uninstall-worker",
                L"--root", installRoot.wstring(),
                L"--shortcuts", utf8ToWide(shortcutsRaw),
                L"--parent-pid", std::to_wstring(GetCurrentProcessId()),
            };
            if (quiet) helperArgs.push_back(L"--quiet");
            if (wipe) helperArgs.push_back(L"--wipe");
            if (confirmWipe) helperArgs.push_back(L"--confirm-wipe");
            for (const fs::path& dir : userDataDirs) {
                helperArgs.push_back(L"--user-data");
                helperArgs.push_back(dir.wstring());
            }
            if (!launchProcessDetached(helperExe.wstring(), helperArgs, helperDir.wstring())) {
                fs::remove_all(helperDir, ec);
                printLineUtf8("uninstall: cannot launch self-removal helper");
                return 1;
            }
            // Parent exits promptly so the helper (which waits for this PID) can delete the install root
            // including this executable; never wait for the helper here or it deadlocks on --parent-pid.
            return 0;
        }
        if (uninstallWorker && parentPid != 0) {
            HANDLE parent = OpenProcess(SYNCHRONIZE, FALSE, parentPid);
            if (parent != nullptr) {
                WaitForSingleObject(parent, 60000);
                CloseHandle(parent);
            }
        }
        // Unregister shell identity/shortcuts before removing runtime files. Use current selected version for hook.
        std::string currentVersion;
        if (readCurrentVersion(installRoot, currentVersion)) {
            std::vector<std::string> hookArgs = {"--xmusic-uninstall-hooks", wideToUtf8(installRoot.wstring()),
                                                 "--shortcuts", shortcutsRaw};
            if (!runJvmHook(installRoot, currentVersion, hookArgs)) {
                printLineUtf8("uninstall: shell cleanup hook did not complete; continuing with file removal");
            }
        }
        for (fs::path& dir : userDataDirs) dir = fs::absolute(dir).lexically_normal();
        xmusic::installer::StdInstallerFs fs;
        xmusic::installer::UninstallRequest request;
        request.installRoot = installRoot;
        request.wipeUserData = wipe;
        request.wipeConfirmed = confirmWipe;
        request.userDataDirs = userDataDirs;
        collectProfileRoots(request.allowedProfileRoots);
        xmusic::installer::UninstallResult result = xmusic::installer::uninstallRelease(fs, request);
        if (!result.ok) {
            printLineUtf8("uninstall failed: " + result.error);
            return 1;
        }
        if (uninstallWorker) {
            const fs::path selfPath(selfExe);
            scheduleSelfDelete(selfPath, selfPath.parent_path());
        }
        printLineUtf8(quiet ? "uninstall: ok (quiet)" : "uninstall: ok");
        return 0;
    }

    printLineUtf8("no mode selected (use --install or --uninstall)");
    return 2;
}
