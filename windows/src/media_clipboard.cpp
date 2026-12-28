#include "media_clipboard.h"
#include "content_validator.h"
#include "utf8_util.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <knownfolders.h>
#include <objbase.h>
#include <shellapi.h>
#include <shlobj.h>
#include <wincodec.h>
#include <wrl/client.h>

#include <algorithm>
#include <cstring>
#include <fstream>

namespace seamless {

namespace {

using Microsoft::WRL::ComPtr;

constexpr int kClipboardRetries = 5;
constexpr DWORD kClipboardRetryDelayMs = 20;

bool OpenClipboardWithRetry(HWND hwnd) {
    for (int i = 0; i < kClipboardRetries; ++i) {
        if (OpenClipboard(hwnd)) {
            return true;
        }
        if (i + 1 < kClipboardRetries) {
            Sleep(kClipboardRetryDelayMs);
        }
    }
    return false;
}

bool EncodeBgraToPng(
    IWICImagingFactory* factory,
    UINT width,
    UINT height,
    UINT stride,
    const std::vector<uint8_t>& bgraPixels,
    std::vector<uint8_t>& outPng) {
    ComPtr<IStream> memStream;
    if (FAILED(CreateStreamOnHGlobal(nullptr, TRUE, &memStream))) {
        return false;
    }

    ComPtr<IWICBitmapEncoder> encoder;
    if (FAILED(factory->CreateEncoder(GUID_ContainerFormatPng, nullptr, &encoder))) {
        return false;
    }
    if (FAILED(encoder->Initialize(memStream.Get(), WICBitmapEncoderNoCache))) {
        return false;
    }

    ComPtr<IWICBitmapFrameEncode> frame;
    if (FAILED(encoder->CreateNewFrame(&frame, nullptr))) {
        return false;
    }
    if (FAILED(frame->Initialize(nullptr))) {
        return false;
    }
    if (FAILED(frame->SetSize(width, height))) {
        return false;
    }
    WICPixelFormatGUID pixFmt = GUID_WICPixelFormat32bppBGRA;
    if (FAILED(frame->SetPixelFormat(&pixFmt))) {
        return false;
    }
    if (FAILED(frame->WritePixels(
            height,
            stride,
            static_cast<UINT>(bgraPixels.size()),
            const_cast<BYTE*>(bgraPixels.data())))) {
        return false;
    }
    if (FAILED(frame->Commit()) || FAILED(encoder->Commit())) {
        return false;
    }

    HGLOBAL hMem = nullptr;
    if (FAILED(GetHGlobalFromStream(memStream.Get(), &hMem)) || !hMem) {
        return false;
    }
    const SIZE_T sz = GlobalSize(hMem);
    const void* ptr = GlobalLock(hMem);
    if (!ptr || sz == 0) {
        if (ptr) GlobalUnlock(hMem);
        return false;
    }
    outPng.assign(static_cast<const uint8_t*>(ptr), static_cast<const uint8_t*>(ptr) + sz);
    GlobalUnlock(hMem);
    return !outPng.empty();
}

bool ConvertDibToPng(const uint8_t* dibData, size_t dibSize, std::vector<uint8_t>& outPng) {
    if (!dibData || dibSize < sizeof(BITMAPINFOHEADER)) {
        return false;
    }
    // 构造内存 BMP 文件（BITMAPFILEHEADER + DIB 数据）交由 WIC 统一解码（兼容 DIB / DIBV5 / 各种位深）
    const auto* bih = reinterpret_cast<const BITMAPINFOHEADER*>(dibData);
    if (bih->biSize < sizeof(BITMAPINFOHEADER) || bih->biSize > dibSize) {
        return false;
    }

    DWORD colorTableBytes = 0;
    if (bih->biBitCount <= 8) {
        const DWORD colors = (bih->biClrUsed > 0) ? bih->biClrUsed : (1u << bih->biBitCount);
        colorTableBytes = colors * sizeof(RGBQUAD);
    } else if (bih->biCompression == BI_BITFIELDS && bih->biSize == sizeof(BITMAPINFOHEADER)) {
        colorTableBytes = 3 * sizeof(DWORD);
    }

    const size_t bmpSize = sizeof(BITMAPFILEHEADER) + dibSize;
    std::vector<uint8_t> bmp(bmpSize);
    BITMAPFILEHEADER bfh{};
    bfh.bfType = 0x4D42;  // "BM"
    bfh.bfSize = static_cast<DWORD>(bmpSize);
    bfh.bfOffBits = static_cast<DWORD>(sizeof(BITMAPFILEHEADER) + bih->biSize + colorTableBytes);
    std::memcpy(bmp.data(), &bfh, sizeof(bfh));
    std::memcpy(bmp.data() + sizeof(bfh), dibData, dibSize);

    const HRESULT comHr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    const bool needUninit = SUCCEEDED(comHr);

    bool ok = false;
    {
        ComPtr<IWICImagingFactory> factory;
        if (SUCCEEDED(CoCreateInstance(
                CLSID_WICImagingFactory,
                nullptr,
                CLSCTX_INPROC_SERVER,
                IID_PPV_ARGS(&factory)))) {
            ComPtr<IWICStream> wicStream;
            if (SUCCEEDED(factory->CreateStream(&wicStream)) &&
                SUCCEEDED(wicStream->InitializeFromMemory(bmp.data(), static_cast<DWORD>(bmp.size())))) {
                ComPtr<IWICBitmapDecoder> decoder;
                if (SUCCEEDED(factory->CreateDecoderFromStream(
                        wicStream.Get(), nullptr, WICDecodeMetadataCacheOnLoad, &decoder))) {
                    ComPtr<IWICBitmapFrameDecode> frame;
                    if (SUCCEEDED(decoder->GetFrame(0, &frame))) {
                        UINT w = 0, h = 0;
                        if (SUCCEEDED(frame->GetSize(&w, &h)) && w > 0 && h > 0) {
                            ComPtr<IWICFormatConverter> converter;
                            if (SUCCEEDED(factory->CreateFormatConverter(&converter)) &&
                                SUCCEEDED(converter->Initialize(
                                    frame.Get(),
                                    GUID_WICPixelFormat32bppBGRA,
                                    WICBitmapDitherTypeNone,
                                    nullptr,
                                    0.0,
                                    WICBitmapPaletteTypeCustom))) {
                                const UINT stride = w * 4;
                                std::vector<uint8_t> pixels(static_cast<size_t>(stride) * h);
                                if (SUCCEEDED(converter->CopyPixels(
                                        nullptr, stride, static_cast<UINT>(pixels.size()), pixels.data()))) {
                                    ok = EncodeBgraToPng(factory.Get(), w, h, stride, pixels, outPng);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (needUninit) {
        CoUninitialize();
    }
    return ok;
}

bool DecodeImageToDibAndPng(
    const std::vector<uint8_t>& imageBytes,
    const std::string& mimeType,
    std::vector<uint8_t>& outDib,
    std::vector<uint8_t>& outPng) {
    if (imageBytes.empty()) {
        return false;
    }

    const HRESULT comHr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    const bool needUninit = SUCCEEDED(comHr);

    bool ok = false;
    {
        ComPtr<IWICImagingFactory> factory;
        if (SUCCEEDED(CoCreateInstance(
                CLSID_WICImagingFactory,
                nullptr,
                CLSCTX_INPROC_SERVER,
                IID_PPV_ARGS(&factory)))) {
            ComPtr<IWICStream> wicStream;
            if (SUCCEEDED(factory->CreateStream(&wicStream)) &&
                SUCCEEDED(wicStream->InitializeFromMemory(
                    const_cast<BYTE*>(imageBytes.data()),
                    static_cast<DWORD>(imageBytes.size())))) {
                ComPtr<IWICBitmapDecoder> decoder;
                if (SUCCEEDED(factory->CreateDecoderFromStream(
                        wicStream.Get(), nullptr, WICDecodeMetadataCacheOnLoad, &decoder))) {
                    ComPtr<IWICBitmapFrameDecode> frame;
                    if (SUCCEEDED(decoder->GetFrame(0, &frame))) {
                        UINT w = 0, h = 0;
                        if (SUCCEEDED(frame->GetSize(&w, &h)) && w > 0 && h > 0 &&
                            static_cast<uint64_t>(w) * h <= 64ULL * 1024ULL * 1024ULL) {
                            ComPtr<IWICFormatConverter> converter;
                            if (SUCCEEDED(factory->CreateFormatConverter(&converter)) &&
                                SUCCEEDED(converter->Initialize(
                                    frame.Get(),
                                    GUID_WICPixelFormat32bppBGRA,
                                    WICBitmapDitherTypeNone,
                                    nullptr,
                                    0.0,
                                    WICBitmapPaletteTypeCustom))) {
                                const UINT stride = w * 4;
                                std::vector<uint8_t> topDown(static_cast<size_t>(stride) * h);
                                if (SUCCEEDED(converter->CopyPixels(
                                        nullptr, stride, static_cast<UINT>(topDown.size()), topDown.data()))) {
                                    // 生成标准 bottom-up 32bpp CF_DIB，兼容所有 Windows 应用粘贴
                                    BITMAPINFOHEADER bih{};
                                    bih.biSize = sizeof(BITMAPINFOHEADER);
                                    bih.biWidth = static_cast<LONG>(w);
                                    bih.biHeight = static_cast<LONG>(h);  // positive = bottom-up
                                    bih.biPlanes = 1;
                                    bih.biBitCount = 32;
                                    bih.biCompression = BI_RGB;
                                    bih.biSizeImage = static_cast<DWORD>(topDown.size());

                                    outDib.resize(sizeof(BITMAPINFOHEADER) + topDown.size());
                                    std::memcpy(outDib.data(), &bih, sizeof(bih));
                                    uint8_t* dstBits = outDib.data() + sizeof(bih);
                                    for (UINT row = 0; row < h; ++row) {
                                        const uint8_t* srcRow = topDown.data() + static_cast<size_t>(h - 1 - row) * stride;
                                        std::memcpy(dstBits + static_cast<size_t>(row) * stride, srcRow, stride);
                                    }

                                    if (mimeType == "image/png") {
                                        outPng = imageBytes;
                                    } else {
                                        EncodeBgraToPng(factory.Get(), w, h, stride, topDown, outPng);
                                    }
                                    ok = true;
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (needUninit) {
        CoUninitialize();
    }
    return ok;
}

bool ReadFileToBytes(const std::filesystem::path& path, std::vector<uint8_t>& outBytes, std::wstring& outErr) {
    std::error_code ec;
    if (!std::filesystem::is_regular_file(path, ec)) {
        outErr = L"剪贴板中的项目不是常规文件（暂不支持直接投送文件夹）";
        return false;
    }
    const auto fileSize = std::filesystem::file_size(path, ec);
    if (ec) {
        outErr = L"无法读取文件大小";
        return false;
    }
    if (fileSize == 0) {
        outErr = L"所选文件为空，无法投送";
        return false;
    }
    if (fileSize > kP2pMaxPayloadBytes) {
        outErr = L"文件超过 100 MB 上限，无法投送";
        return false;
    }

    std::ifstream ifs(path, std::ios::binary);
    if (!ifs.is_open()) {
        outErr = L"无法打开文件读取内容";
        return false;
    }
    outBytes.resize(static_cast<size_t>(fileSize));
    ifs.read(reinterpret_cast<char*>(outBytes.data()), static_cast<std::streamsize>(fileSize));
    if (!ifs) {
        outBytes.clear();
        outErr = L"读取文件内容失败";
        return false;
    }
    return true;
}

}  // namespace

MediaClipboardReadResult ReadClipboardAnyContent(void* ownerHwnd) {
    MediaClipboardReadResult result;
    HWND hwnd = static_cast<HWND>(ownerHwnd);
    if (!OpenClipboardWithRetry(hwnd)) {
        result.status = MediaClipboardStatus::LockFailed;
        result.errorDetail = L"剪贴板正被其他程序占用，请稍后重试。";
        return result;
    }

    // 1. 优先检测文件（CF_HDROP，资源管理器 Ctrl+C 复制的 PDF/Word/PNG 等）
    if (IsClipboardFormatAvailable(CF_HDROP)) {
        HDROP hDrop = static_cast<HDROP>(GetClipboardData(CF_HDROP));
        std::wstring firstPath;
        if (hDrop) {
            const UINT count = DragQueryFileW(hDrop, 0xFFFFFFFF, nullptr, 0);
            if (count > 0) {
                const UINT len = DragQueryFileW(hDrop, 0, nullptr, 0);
                if (len > 0) {
                    firstPath.resize(len);
                    DragQueryFileW(hDrop, 0, firstPath.data(), len + 1);
                }
            }
        }
        CloseClipboard();

        if (!firstPath.empty()) {
            std::filesystem::path fsPath(firstPath);
            std::vector<uint8_t> fileBytes;
            std::wstring err;
            if (!ReadFileToBytes(fsPath, fileBytes, err)) {
                result.status = (err.find(L"100 MB") != std::wstring::npos)
                    ? MediaClipboardStatus::SizeExceeded
                    : MediaClipboardStatus::FileReadError;
                result.errorDetail = err;
                return result;
            }
            const std::string fileNameUtf8 = WideToUtf8(fsPath.filename().wstring());
            const bool isImg = IsImageFileExtension(fileNameUtf8);
            const TransferContentKind declaredKind = isImg ? TransferContentKind::Image : TransferContentKind::File;
            const std::string inferredMime = InferMimeFromExtension(fileNameUtf8);
            const auto validation = ValidateTransferContent(declaredKind, inferredMime, fileNameUtf8, fileBytes);
            if (!validation.valid) {
                result.status = MediaClipboardStatus::FormatError;
                result.errorDetail = Utf8ToWide(validation.errorMessage);
                return result;
            }
            result.status = MediaClipboardStatus::Ok;
            result.payload.kind = validation.resolvedKind;
            result.payload.mimeType = validation.resolvedMime;
            result.payload.fileName = validation.sanitizedFileName;
            result.payload.bytes = std::move(fileBytes);
            result.payload.previewText = Utf8ToWide(validation.sanitizedFileName);
            return result;
        }
        result.status = MediaClipboardStatus::Empty;
        result.errorDetail = L"剪贴板中没有有效文件。";
        return result;
    }

    // 2. 检测剪贴板图片（优先原生 PNG 格式，其次 CF_DIBV5 / CF_DIB 转码为 PNG）
    const UINT cfPng = RegisterClipboardFormatW(L"PNG");
    if (cfPng != 0 && IsClipboardFormatAvailable(cfPng)) {
        HANDLE hData = GetClipboardData(cfPng);
        std::vector<uint8_t> pngBytes;
        if (hData) {
            const SIZE_T sz = GlobalSize(hData);
            const void* ptr = GlobalLock(hData);
            if (ptr && sz > 0) {
                pngBytes.assign(static_cast<const uint8_t*>(ptr), static_cast<const uint8_t*>(ptr) + sz);
                GlobalUnlock(hData);
            }
        }
        CloseClipboard();
        if (!pngBytes.empty()) {
            const auto validation = ValidateTransferContent(
                TransferContentKind::Image, "image/png", "clipboard.png", pngBytes);
            if (!validation.valid) {
                result.status = MediaClipboardStatus::FormatError;
                result.errorDetail = Utf8ToWide(validation.errorMessage);
                return result;
            }
            result.status = MediaClipboardStatus::Ok;
            result.payload.kind = TransferContentKind::Image;
            result.payload.mimeType = validation.resolvedMime;
            result.payload.fileName = validation.sanitizedFileName;
            result.payload.bytes = std::move(pngBytes);
            result.payload.previewText = L"剪贴板图片 (PNG)";
            return result;
        }
        result.status = MediaClipboardStatus::Empty;
        return result;
    }

    UINT dibFmt = 0;
    if (IsClipboardFormatAvailable(CF_DIBV5)) {
        dibFmt = CF_DIBV5;
    } else if (IsClipboardFormatAvailable(CF_DIB)) {
        dibFmt = CF_DIB;
    }
    if (dibFmt != 0) {
        HANDLE hData = GetClipboardData(dibFmt);
        std::vector<uint8_t> dibBytes;
        if (hData) {
            const SIZE_T sz = GlobalSize(hData);
            const void* ptr = GlobalLock(hData);
            if (ptr && sz > 0) {
                dibBytes.assign(static_cast<const uint8_t*>(ptr), static_cast<const uint8_t*>(ptr) + sz);
                GlobalUnlock(hData);
            }
        }
        CloseClipboard();

        std::vector<uint8_t> pngBytes;
        if (!dibBytes.empty() && ConvertDibToPng(dibBytes.data(), dibBytes.size(), pngBytes)) {
            result.status = MediaClipboardStatus::Ok;
            result.payload.kind = TransferContentKind::Image;
            result.payload.mimeType = "image/png";
            result.payload.fileName = "clipboard.png";
            result.payload.bytes = std::move(pngBytes);
            result.payload.previewText = L"剪贴板图片 (PNG)";
            return result;
        }
        result.status = MediaClipboardStatus::FormatError;
        result.errorDetail = L"剪贴板位图编码为 PNG 失败。";
        return result;
    }

    // 3. 检测剪贴板文本（CF_UNICODETEXT）
    if (IsClipboardFormatAvailable(CF_UNICODETEXT)) {
        HANDLE hData = GetClipboardData(CF_UNICODETEXT);
        std::wstring text;
        if (hData) {
            const auto* raw = static_cast<const wchar_t*>(GlobalLock(hData));
            if (raw) {
                text.assign(raw);
                GlobalUnlock(hData);
            }
        }
        CloseClipboard();

        if (!text.empty()) {
            const std::string utf8 = WideToUtf8(text);
            if (!utf8.empty()) {
                result.status = MediaClipboardStatus::Ok;
                result.payload.kind = TransferContentKind::Text;
                result.payload.mimeType = "text/plain; charset=utf-8";
                result.payload.fileName = "clipboard.txt";
                result.payload.bytes.assign(utf8.begin(), utf8.end());
                result.payload.previewText = BuildNotificationPreview(text, 40);
                return result;
            }
        }
        result.status = MediaClipboardStatus::Empty;
        result.errorDetail = L"当前剪贴板为空。";
        return result;
    }

    CloseClipboard();
    result.status = MediaClipboardStatus::Empty;
    result.errorDetail = L"当前剪贴板无支持的文本、图片或文件内容。";
    return result;
}

bool WriteImageBytesToClipboard(
    void* ownerHwnd,
    const std::vector<uint8_t>& imageBytes,
    const std::string& mimeType,
    std::string& outError) {
    std::vector<uint8_t> dibBytes;
    std::vector<uint8_t> pngBytes;
    if (!DecodeImageToDibAndPng(imageBytes, mimeType, dibBytes, pngBytes)) {
        outError = "WIC 解码图片失败";
        return false;
    }

    HWND hwnd = static_cast<HWND>(ownerHwnd);
    if (!OpenClipboardWithRetry(hwnd)) {
        outError = "打开系统剪贴板失败 (err=" + std::to_string(GetLastError()) + ")";
        return false;
    }

    if (!EmptyClipboard()) {
        outError = "清空剪贴板失败";
        CloseClipboard();
        return false;
    }

    auto putFormat = [](UINT fmt, const std::vector<uint8_t>& bytes) -> bool {
        if (bytes.empty()) return false;
        HGLOBAL hMem = GlobalAlloc(GMEM_MOVEABLE, bytes.size());
        if (!hMem) return false;
        void* dst = GlobalLock(hMem);
        if (!dst) {
            GlobalFree(hMem);
            return false;
        }
        std::memcpy(dst, bytes.data(), bytes.size());
        GlobalUnlock(hMem);
        if (SetClipboardData(fmt, hMem) == nullptr) {
            GlobalFree(hMem);
            return false;
        }
        return true;
    };

    const bool dibOk = putFormat(CF_DIB, dibBytes);
    const UINT cfPng = RegisterClipboardFormatW(L"PNG");
    if (cfPng != 0 && !pngBytes.empty()) {
        putFormat(cfPng, pngBytes);
    }

    CloseClipboard();
    if (!dibOk) {
        outError = "写入 CF_DIB 到剪贴板失败";
        return false;
    }
    return true;
}

std::filesystem::path ResolveWindowsDownloadsDir() {
    PWSTR rawPath = nullptr;
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_Downloads, KF_FLAG_CREATE, nullptr, &rawPath)) && rawPath) {
        std::filesystem::path dir(rawPath);
        CoTaskMemFree(rawPath);
        return dir;
    }
    wchar_t profile[MAX_PATH]{};
    const DWORD len = GetEnvironmentVariableW(L"USERPROFILE", profile, MAX_PATH);
    if (len > 0 && len < MAX_PATH) {
        return std::filesystem::path(profile) / L"Downloads";
    }
    return std::filesystem::temp_directory_path();
}

std::filesystem::path ResolveUniqueDownloadPath(
    const std::filesystem::path& dir,
    const std::string& sanitizedFileName) {
    const std::wstring wideName = Utf8ToWide(sanitizedFileName);
    std::filesystem::path candidate = dir / wideName;
    std::error_code ec;
    if (!std::filesystem::exists(candidate, ec)) {
        return candidate;
    }

    const std::wstring stem = candidate.stem().wstring();
    const std::wstring ext = candidate.extension().wstring();
    for (int i = 1; i <= 9999; ++i) {
        std::filesystem::path next = dir / (stem + L" (" + std::to_wstring(i) + L")" + ext);
        if (!std::filesystem::exists(next, ec)) {
            return next;
        }
    }
    return dir / (stem + L"_" + std::to_wstring(GetTickCount64()) + ext);
}

bool SaveBinaryFileToDirectory(
    const std::filesystem::path& targetDir,
    const std::string& rawFileName,
    const std::vector<uint8_t>& data,
    std::filesystem::path& outSavedPath,
    std::string& outError) {
    std::error_code ec;
    std::filesystem::create_directories(targetDir, ec);
    if (ec) {
        outError = "无法创建下载目录: " + ec.message();
        return false;
    }

    const std::string safeName = SanitizeFileName(rawFileName, "received_file.bin");
    const std::filesystem::path finalPath = ResolveUniqueDownloadPath(targetDir, safeName);
    const std::filesystem::path partPath = finalPath.wstring() + L".seamless.part";

    {
        std::ofstream ofs(partPath, std::ios::binary | std::ios::trunc);
        if (!ofs.is_open()) {
            outError = "无法创建临时写入文件";
            return false;
        }
        if (!data.empty()) {
            ofs.write(reinterpret_cast<const char*>(data.data()), static_cast<std::streamsize>(data.size()));
            if (!ofs) {
                ofs.close();
                std::filesystem::remove(partPath, ec);
                outError = "写入文件内容失败（可能磁盘空间不足）";
                return false;
            }
        }
        ofs.flush();
    }

    std::filesystem::rename(partPath, finalPath, ec);
    if (ec) {
        std::filesystem::remove(partPath, ec);
        outError = "原子提交目标文件失败: " + ec.message();
        return false;
    }

    outSavedPath = finalPath;
    return true;
}

}  // namespace seamless
