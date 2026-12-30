// Windows-only Media Foundation worker backend.
// All Media Foundation (mfplat/mfreadwrite), WinHTTP and COM entry points are resolved with LoadLibraryW /
// GetProcAddress. Only static GUID data (mfuuid.lib) and kernel32 are linked, so xmusic-video-worker.exe still
// starts and reports honest unavailability when the MF runtime is absent.
#include "win_mf_backend.h"
#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <objbase.h>
#include <propidl.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfobjects.h>
#include <mfreadwrite.h>
#include <winhttp.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace xmv {

namespace {

constexpr uint64_t kMaxDownloadBytes = 64ull * 1024ull * 1024ull;
constexpr uint64_t kDownloadTimeoutMs = 25000;
constexpr uint32_t kMaxOutputWidth = 640;
constexpr uint32_t kMaxOutputHeight = 360;

template <typename T>
class ComPtr {
public:
    ComPtr() = default;
    ~ComPtr() { reset(); }
    ComPtr(const ComPtr&) = delete;
    ComPtr& operator=(const ComPtr&) = delete;

    T** put() {
        reset();
        return &ptr_;
    }
    T* get() const { return ptr_; }
    T* operator->() const { return ptr_; }
    explicit operator bool() const { return ptr_ != nullptr; }
    void reset() {
        if (ptr_ != nullptr) {
            ptr_->Release();
            ptr_ = nullptr;
        }
    }

private:
    T* ptr_ = nullptr;
};

std::wstring utf8ToWide(const std::string& s) {
    if (s.empty()) return {};
    int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    if (n <= 0) return {};
    std::wstring out(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), n);
    return out;
}

std::wstring fileUrlFromPath(const std::wstring& path) {
    std::wstring out = L"file:///";
    for (wchar_t c : path) {
        if (c == L'\\') out.push_back(L'/');
        else if (c == L' ') out += L"%20";
        else if (c == L'#') out += L"%23";
        else if (c == L'%') out += L"%25";
        else out.push_back(c);
    }
    return out;
}

// ---- dynamic Media Foundation / COM loader ----------------------------------------------------------------------

class MfApi {
public:
    using PfnMFStartup = HRESULT(WINAPI*)(ULONG, DWORD);
    using PfnMFShutdown = HRESULT(WINAPI*)();
    using PfnMFCreateMediaType = HRESULT(WINAPI*)(IMFMediaType**);
    using PfnMFCreateAttributes = HRESULT(WINAPI*)(IMFAttributes**, UINT32);
    using PfnMFCreateSourceReaderFromURL = HRESULT(WINAPI*)(LPCWSTR, IMFAttributes*, IMFSourceReader**);
    using PfnCoInitializeEx = HRESULT(WINAPI*)(LPVOID, DWORD);
    using PfnCoUninitialize = void(WINAPI*)();

    static MfApi& instance() {
        static MfApi api;
        return api;
    }

    bool available() {
        std::call_once(once_, [this] { initialize(); });
        return ready_;
    }

    PfnMFStartup mfStartup = nullptr;
    PfnMFShutdown mfShutdown = nullptr;
    PfnMFCreateMediaType createMediaType = nullptr;
    PfnMFCreateAttributes createAttributes = nullptr;
    PfnMFCreateSourceReaderFromURL createSourceReaderFromURL = nullptr;
    PfnCoInitializeEx coInitializeEx = nullptr;
    PfnCoUninitialize coUninitialize = nullptr;

private:
    void initialize() {
        HMODULE mfplat = LoadLibraryW(L"mfplat.dll");
        HMODULE mfreadwrite = LoadLibraryW(L"mfreadwrite.dll");
        HMODULE ole32 = LoadLibraryW(L"ole32.dll");
        if (mfplat == nullptr || mfreadwrite == nullptr || ole32 == nullptr) {
            ready_ = false;
            return;
        }
        mfStartup = reinterpret_cast<PfnMFStartup>(reinterpret_cast<void*>(GetProcAddress(mfplat, "MFStartup")));
        mfShutdown = reinterpret_cast<PfnMFShutdown>(reinterpret_cast<void*>(GetProcAddress(mfplat, "MFShutdown")));
        createMediaType = reinterpret_cast<PfnMFCreateMediaType>(
            reinterpret_cast<void*>(GetProcAddress(mfplat, "MFCreateMediaType")));
        createAttributes = reinterpret_cast<PfnMFCreateAttributes>(
            reinterpret_cast<void*>(GetProcAddress(mfplat, "MFCreateAttributes")));
        createSourceReaderFromURL = reinterpret_cast<PfnMFCreateSourceReaderFromURL>(
            reinterpret_cast<void*>(GetProcAddress(mfreadwrite, "MFCreateSourceReaderFromURL")));
        coInitializeEx = reinterpret_cast<PfnCoInitializeEx>(
            reinterpret_cast<void*>(GetProcAddress(ole32, "CoInitializeEx")));
        coUninitialize = reinterpret_cast<PfnCoUninitialize>(
            reinterpret_cast<void*>(GetProcAddress(ole32, "CoUninitialize")));
        if (mfStartup == nullptr || createMediaType == nullptr || createAttributes == nullptr ||
            createSourceReaderFromURL == nullptr) {
            ready_ = false;
            return;
        }
        if (coInitializeEx != nullptr) {
            HRESULT hr = coInitializeEx(nullptr, COINIT_MULTITHREADED);
            comInitialized_ = SUCCEEDED(hr);
        }
        if (FAILED(mfStartup(MF_VERSION, 0))) {
            ready_ = false;
            return;
        }
        ready_ = true;
    }

    std::once_flag once_;
    bool ready_ = false;
    bool comInitialized_ = false;
};

// ---- dynamic WinHTTP loader -------------------------------------------------------------------------------------

class WinHttpApi {
public:
    using PfnOpen = HINTERNET(WINAPI*)(LPCWSTR, DWORD, LPCWSTR, LPCWSTR, DWORD);
    using PfnConnect = HINTERNET(WINAPI*)(HINTERNET, LPCWSTR, INTERNET_PORT, DWORD);
    using PfnOpenRequest = HINTERNET(WINAPI*)(HINTERNET, LPCWSTR, LPCWSTR, LPCWSTR, LPCWSTR, LPCWSTR*, DWORD);
    using PfnSendRequest = BOOL(WINAPI*)(HINTERNET, LPCWSTR, DWORD, LPVOID, DWORD, DWORD, DWORD_PTR);
    using PfnReceiveResponse = BOOL(WINAPI*)(HINTERNET, LPVOID);
    using PfnQueryHeaders = BOOL(WINAPI*)(HINTERNET, DWORD, LPCWSTR, LPVOID, LPDWORD, LPDWORD);
    using PfnReadData = BOOL(WINAPI*)(HINTERNET, LPVOID, DWORD, LPDWORD);
    using PfnSetTimeouts = BOOL(WINAPI*)(HINTERNET, int, int, int, int);
    using PfnSetOption = BOOL(WINAPI*)(HINTERNET, DWORD, LPVOID, DWORD);
    using PfnCloseHandle = BOOL(WINAPI*)(HINTERNET);

    static WinHttpApi& instance() {
        static WinHttpApi api;
        return api;
    }

    bool available() {
        std::call_once(once_, [this] { initialize(); });
        return ready_;
    }

    PfnOpen open = nullptr;
    PfnConnect connect = nullptr;
    PfnOpenRequest openRequest = nullptr;
    PfnSendRequest sendRequest = nullptr;
    PfnReceiveResponse receiveResponse = nullptr;
    PfnQueryHeaders queryHeaders = nullptr;
    PfnReadData readData = nullptr;
    PfnSetTimeouts setTimeouts = nullptr;
    PfnSetOption setOption = nullptr;
    PfnCloseHandle closeHandle = nullptr;

private:
    void initialize() {
        HMODULE mod = LoadLibraryW(L"winhttp.dll");
        if (mod == nullptr) return;
        open = reinterpret_cast<PfnOpen>(reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpOpen")));
        connect = reinterpret_cast<PfnConnect>(reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpConnect")));
        openRequest = reinterpret_cast<PfnOpenRequest>(reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpOpenRequest")));
        sendRequest = reinterpret_cast<PfnSendRequest>(reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpSendRequest")));
        receiveResponse = reinterpret_cast<PfnReceiveResponse>(
            reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpReceiveResponse")));
        queryHeaders = reinterpret_cast<PfnQueryHeaders>(reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpQueryHeaders")));
        readData = reinterpret_cast<PfnReadData>(reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpReadData")));
        setTimeouts = reinterpret_cast<PfnSetTimeouts>(reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpSetTimeouts")));
        setOption = reinterpret_cast<PfnSetOption>(reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpSetOption")));
        closeHandle = reinterpret_cast<PfnCloseHandle>(reinterpret_cast<void*>(GetProcAddress(mod, "WinHttpCloseHandle")));
        ready_ = open != nullptr && connect != nullptr && openRequest != nullptr && sendRequest != nullptr &&
                 receiveResponse != nullptr && queryHeaders != nullptr && readData != nullptr &&
                 setTimeouts != nullptr && closeHandle != nullptr;
    }

    std::once_flag once_;
    bool ready_ = false;
};

// Owned temp file; FILE_FLAG_DELETE_ON_CLOSE removes it even if the worker process is terminated abruptly.
class WindowsOwnedTempFile {
public:
    WindowsOwnedTempFile() = default;
    ~WindowsOwnedTempFile() { close(); }
    WindowsOwnedTempFile(const WindowsOwnedTempFile&) = delete;
    WindowsOwnedTempFile& operator=(const WindowsOwnedTempFile&) = delete;

    bool create(std::wstring& pathOut) {
        close();
        wchar_t tempDir[MAX_PATH + 1] = {};
        DWORD n = GetTempPathW(MAX_PATH, tempDir);
        if (n == 0 || n > MAX_PATH) return false;
        static std::atomic<uint64_t> counter{0};
        uint64_t seq = counter.fetch_add(1) + 1;
        uint64_t stamp = GetTickCount64();
        DWORD pid = GetCurrentProcessId();
        for (int attempt = 0; attempt < 16; ++attempt) {
            std::wstring name = L"xmusic-video-" + std::to_wstring(pid) + L"-" + std::to_wstring(stamp) + L"-" +
                                std::to_wstring(seq) + L"-" + std::to_wstring(attempt) + L".tmp";
            std::wstring path = std::wstring(tempDir) + name;
            HANDLE h = CreateFileW(path.c_str(), GENERIC_READ | GENERIC_WRITE,
                                   FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr, CREATE_NEW,
                                   FILE_ATTRIBUTE_TEMPORARY | FILE_FLAG_DELETE_ON_CLOSE | FILE_FLAG_SEQUENTIAL_SCAN,
                                   nullptr);
            if (h != INVALID_HANDLE_VALUE) {
                handle_ = h;
                path_ = path;
                pathOut = path;
                return true;
            }
        }
        return false;
    }

    bool writeAll(const uint8_t* data, DWORD len) {
        if (handle_ == INVALID_HANDLE_VALUE) return false;
        DWORD offset = 0;
        while (offset < len) {
            DWORD written = 0;
            if (!WriteFile(handle_, data + offset, len - offset, &written, nullptr) || written == 0) return false;
            offset += written;
        }
        return true;
    }

    void close() {
        if (handle_ != INVALID_HANDLE_VALUE) {
            CloseHandle(handle_);
            handle_ = INVALID_HANDLE_VALUE;
        }
        if (!path_.empty()) {
            // DeleteFileW is best-effort; DELETE_ON_CLOSE already handled normal/abrupt close.
            DeleteFileW(path_.c_str());
            path_.clear();
        }
    }

private:
    HANDLE handle_ = INVALID_HANDLE_VALUE;
    std::wstring path_;
};

struct InternetHandle {
    HINTERNET h = nullptr;
    WinHttpApi::PfnCloseHandle closer = nullptr;
    ~InternetHandle() {
        if (h != nullptr && closer != nullptr) closer(h);
    }
};

bool downloadClip(const std::string& url, const std::string& userAgent, const std::atomic<bool>* cancel,
                  WindowsOwnedTempFile& outFile, std::wstring& pathOut, std::string& error) {
    WinHttpApi& api = WinHttpApi::instance();
    if (!api.available()) {
        error = "http unavailable";
        return false;
    }
    ParsedHttpsUrl parsed;
    if (!parseHttpsUrl(url, parsed) || !validateUserAgent(userAgent)) {
        error = "invalid clip request";
        return false;
    }
    std::wstring host = utf8ToWide(parsed.host);
    std::wstring path = utf8ToWide(parsed.pathAndQuery);
    std::wstring ua = utf8ToWide(userAgent);
    if (host.empty() || path.empty() || ua.empty()) {
        error = "invalid clip request";
        return false;
    }

    InternetHandle session;
    session.closer = api.closeHandle;
    session.h = api.open(L"xMusic-video/1.0", WINHTTP_ACCESS_TYPE_DEFAULT_PROXY, WINHTTP_NO_PROXY_NAME,
                         WINHTTP_NO_PROXY_BYPASS, 0);
    if (session.h == nullptr) {
        error = "http session failed";
        return false;
    }
    api.setTimeouts(session.h, 5000, 5000, 5000, 10000);

    InternetHandle connect;
    connect.closer = api.closeHandle;
    connect.h = api.connect(session.h, host.c_str(), parsed.port, 0);
    if (connect.h == nullptr) {
        error = "http connect failed";
        return false;
    }

    InternetHandle request;
    request.closer = api.closeHandle;
    request.h = api.openRequest(connect.h, L"GET", path.c_str(), nullptr, WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES,
                                WINHTTP_FLAG_SECURE);
    if (request.h == nullptr) {
        error = "http request failed";
        return false;
    }
    if (api.setOption != nullptr) {
        DWORD disable = WINHTTP_DISABLE_REDIRECTS;
        api.setOption(request.h, WINHTTP_OPTION_DISABLE_FEATURE, &disable, sizeof(disable));
    }
    std::wstring headers = L"User-Agent: " + ua + L"\r\nAccept: */*\r\nConnection: close\r\n";
    if (!api.sendRequest(request.h, headers.c_str(), static_cast<DWORD>(headers.size()), nullptr, 0, 0, 0)) {
        error = "http send failed";
        return false;
    }
    if (!api.receiveResponse(request.h, nullptr)) {
        error = "http response failed";
        return false;
    }
    DWORD status = 0;
    DWORD statusLen = sizeof(status);
    if (!api.queryHeaders(request.h, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER, WINHTTP_HEADER_NAME_BY_INDEX,
                          &status, &statusLen, WINHTTP_NO_HEADER_INDEX)) {
        error = "http status failed";
        return false;
    }
    if (status != 200 && status != 206) {
        error = "http status rejected";
        return false;
    }
    if (!outFile.create(pathOut)) {
        error = "temp file unavailable";
        return false;
    }

    uint8_t buffer[64 * 1024];
    uint64_t total = 0;
    const uint64_t deadline = GetTickCount64() + kDownloadTimeoutMs;
    while (true) {
        if (cancel != nullptr && cancel->load()) {
            error = "cancelled";
            return false;
        }
        if (GetTickCount64() > deadline) {
            error = "download timed out";
            return false;
        }
        DWORD got = 0;
        if (!api.readData(request.h, buffer, sizeof(buffer), &got)) {
            error = "http read failed";
            return false;
        }
        if (got == 0) break;
        if (total + got > kMaxDownloadBytes) {
            error = "clip too large";
            return false;
        }
        if (!outFile.writeAll(buffer, got)) {
            error = "temp write failed";
            return false;
        }
        total += got;
        if (cancel != nullptr && cancel->load()) {
            error = "cancelled";
            return false;
        }
    }
    if (total == 0) {
        error = "empty clip";
        return false;
    }
    return true;
}

void computeOutputSize(uint32_t inW, uint32_t inH, uint32_t& outW, uint32_t& outH) {
    double scale = 1.0;
    if (inW > kMaxOutputWidth) scale = std::min(scale, static_cast<double>(kMaxOutputWidth) / inW);
    if (inH > kMaxOutputHeight) scale = std::min(scale, static_cast<double>(kMaxOutputHeight) / inH);
    outW = std::max(1u, static_cast<uint32_t>(inW * scale + 0.5));
    outH = std::max(1u, static_cast<uint32_t>(inH * scale + 0.5));
}

class MfFrameSource : public FrameSource {
public:
    bool open(const std::string& url, const std::string& userAgent, const std::atomic<bool>* cancel, VideoInfo& info,
              std::string& error) override {
        close();
        MfApi& api = MfApi::instance();
        if (!api.available()) {
            error = "media foundation unavailable";
            return false;
        }
        if (validateClipUrl(url) != UrlVerdict::Ok || !validateUserAgent(userAgent)) {
            error = "invalid clip request";
            return false;
        }
        std::wstring tempPath;
        if (!downloadClip(url, userAgent, cancel, temp_, tempPath, error)) {
            temp_.close();
            return false;
        }
        std::wstring fileUrl = fileUrlFromPath(tempPath);
        ComPtr<IMFAttributes> attrs;
        if (FAILED(api.createAttributes(attrs.put(), 2))) {
            error = "media foundation init failed";
            close();
            return false;
        }
        attrs->SetUINT32(MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING, TRUE);
        HRESULT hr = api.createSourceReaderFromURL(fileUrl.c_str(), attrs.get(), reader_.put());
        if (FAILED(hr) || !reader_) {
            error = "source open failed";
            close();
            return false;
        }
        // Video-only: deselect every stream, then select only the first video stream. No audio stream is decoded.
        reader_->SetStreamSelection(static_cast<DWORD>(MF_SOURCE_READER_ALL_STREAMS), FALSE);
        if (FAILED(reader_->SetStreamSelection(static_cast<DWORD>(MF_SOURCE_READER_FIRST_VIDEO_STREAM), TRUE))) {
            error = "video stream unavailable";
            close();
            return false;
        }
        ComPtr<IMFMediaType> native;
        hr = reader_->GetNativeMediaType(static_cast<DWORD>(MF_SOURCE_READER_FIRST_VIDEO_STREAM), 0, native.put());
        if (FAILED(hr) || !native) {
            error = "video type unavailable";
            close();
            return false;
        }
        UINT64 packed = 0;
        if (FAILED(native->GetUINT64(MF_MT_FRAME_SIZE, &packed)) || packed == 0) {
            error = "video size unavailable";
            close();
            return false;
        }
        uint32_t width = static_cast<uint32_t>(packed >> 32);
        uint32_t height = static_cast<uint32_t>(packed & 0xffffffffu);
        if (width == 0 || height == 0 || width > kMaxFrameDimension || height > kMaxFrameDimension) {
            error = "video size unsupported";
            close();
            return false;
        }
        ComPtr<IMFMediaType> rgb;
        if (FAILED(api.createMediaType(rgb.put()))) {
            error = "media type failed";
            close();
            return false;
        }
        rgb->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        rgb->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_RGB32);
        rgb->SetUINT64(MF_MT_FRAME_SIZE, packed);
        hr = reader_->SetCurrentMediaType(static_cast<DWORD>(MF_SOURCE_READER_FIRST_VIDEO_STREAM), nullptr, rgb.get());
        if (FAILED(hr)) {
            error = "rgb conversion unavailable";
            close();
            return false;
        }
        UINT32 strideU = 0;
        ComPtr<IMFMediaType> currentType;
        if (SUCCEEDED(reader_->GetCurrentMediaType(static_cast<DWORD>(MF_SOURCE_READER_FIRST_VIDEO_STREAM), currentType.put())) &&
            currentType &&
            SUCCEEDED(currentType->GetUINT32(MF_MT_DEFAULT_STRIDE, &strideU))) {
            defaultStride_ = static_cast<int32_t>(strideU);
        } else if (SUCCEEDED(rgb->GetUINT32(MF_MT_DEFAULT_STRIDE, &strideU))) {
            defaultStride_ = static_cast<int32_t>(strideU);
        } else {
            defaultStride_ = static_cast<int32_t>(width * 4);
        }
        if (defaultStride_ == 0) defaultStride_ = static_cast<int32_t>(width * 4);

        PROPVARIANT pv;
        std::memset(&pv, 0, sizeof(pv));
        pv.vt = VT_EMPTY;
        uint64_t durationMs = 0;
        if (SUCCEEDED(reader_->GetPresentationAttribute(static_cast<DWORD>(MF_SOURCE_READER_FIRST_VIDEO_STREAM), MF_PD_DURATION, &pv))) {
            if (pv.vt == VT_UI8) durationMs = pv.uhVal.QuadPart / 10000;
            else if (pv.vt == VT_I8 && pv.hVal.QuadPart > 0) durationMs = static_cast<uint64_t>(pv.hVal.QuadPart / 10000);
        }
        info_ = VideoInfo{width, height, durationMs, 1};
        computeOutputSize(width, height, outW_, outH_);
        info = info_;
        return true;
    }

    void close() override {
        reader_.reset();
        temp_.close();
        info_ = VideoInfo();
        outW_ = outH_ = 0;
        defaultStride_ = 0;
    }

    bool seek(uint64_t ms) override {
        if (!reader_) return false;
        static const GUID kNullGuid = {0, 0, 0, {0, 0, 0, 0, 0, 0, 0, 0}};
        PROPVARIANT pv;
        std::memset(&pv, 0, sizeof(pv));
        pv.vt = VT_I8;
        pv.hVal.QuadPart = static_cast<LONGLONG>(ms) * 10000;
        return SUCCEEDED(reader_->SetCurrentPosition(kNullGuid, pv));
    }

    ReadFrameStatus readFrame(DecodedFrame& out) override {
        if (!reader_ || info_.width == 0 || info_.height == 0) return ReadFrameStatus::Error;
        for (int guard = 0; guard < 16; ++guard) {
            DWORD streamIndex = 0;
            DWORD flags = 0;
            LONGLONG timestamp = 0;
            ComPtr<IMFSample> sample;
            HRESULT hr = reader_->ReadSample(static_cast<DWORD>(MF_SOURCE_READER_FIRST_VIDEO_STREAM), 0, &streamIndex, &flags, &timestamp,
                                             sample.put());
            if (FAILED(hr)) return ReadFrameStatus::Error;
            if (flags & MF_SOURCE_READERF_ENDOFSTREAM) return ReadFrameStatus::EndOfStream;
            if (!sample) continue;
            ComPtr<IMFMediaBuffer> buffer;
            if (FAILED(sample->ConvertToContiguousBuffer(buffer.put())) || !buffer) return ReadFrameStatus::Error;
            BYTE* data = nullptr;
            DWORD maxLen = 0;
            DWORD curLen = 0;
            if (FAILED(buffer->Lock(&data, &maxLen, &curLen)) || data == nullptr) return ReadFrameStatus::Error;
            bool ok = extractFrame(data, curLen, timestamp, out);
            buffer->Unlock();
            if (!ok) return ReadFrameStatus::Error;
            return ReadFrameStatus::Frame;
        }
        return ReadFrameStatus::Error;
    }

private:
    bool extractFrame(const uint8_t* data, DWORD len, LONGLONG timestamp, DecodedFrame& out) {
        const uint32_t w = info_.width;
        const uint32_t h = info_.height;
        if (w == 0 || h == 0 || outW_ == 0 || outH_ == 0) return false;
        int32_t stride = defaultStride_;
        bool bottomUp = stride < 0;
        uint64_t absStride = static_cast<uint64_t>(stride < 0 ? -static_cast<int64_t>(stride) : stride);
        if (absStride < static_cast<uint64_t>(w) * 4u) absStride = static_cast<uint64_t>(w) * 4u;
        if (absStride * h > len) return false;
        const uint8_t* top = bottomUp ? data + absStride * (h - 1) : data;
        const int64_t step = bottomUp ? -static_cast<int64_t>(absStride) : static_cast<int64_t>(absStride);
        out.ptsMs = timestamp > 0 ? static_cast<uint64_t>(timestamp) / 10000 : 0;
        out.width = outW_;
        out.height = outH_;
        out.stride = outW_ * 4;
        out.bgra.assign(static_cast<size_t>(out.stride) * outH_, 0);
        for (uint32_t y = 0; y < outH_; ++y) {
            uint32_t sy = static_cast<uint32_t>((static_cast<uint64_t>(y) * h) / outH_);
            const uint8_t* srcRow = top + static_cast<int64_t>(sy) * step;
            uint8_t* dstRow = out.bgra.data() + static_cast<size_t>(y) * out.stride;
            for (uint32_t x = 0; x < outW_; ++x) {
                uint32_t sx = static_cast<uint32_t>((static_cast<uint64_t>(x) * w) / outW_);
                const uint8_t* src = srcRow + static_cast<size_t>(sx) * 4;
                dstRow[x * 4 + 0] = src[0];
                dstRow[x * 4 + 1] = src[1];
                dstRow[x * 4 + 2] = src[2];
                dstRow[x * 4 + 3] = 255;
            }
        }
        return true;
    }

    ComPtr<IMFSourceReader> reader_;
    WindowsOwnedTempFile temp_;
    VideoInfo info_;
    uint32_t outW_ = 0;
    uint32_t outH_ = 0;
    int32_t defaultStride_ = 0;
};

}  // namespace

std::unique_ptr<FrameSource> WindowsFrameSourceFactory::create() {
    if (!MfApi::instance().available()) return nullptr;
    return std::make_unique<MfFrameSource>();
}

uint32_t WindowsFrameSourceFactory::capabilities() {
    return MfApi::instance().available() ? kCapVideoDecode : 0u;
}

}  // namespace xmv
