#pragma once

#include "p2p_protocol.h"

#include <cstdint>
#include <filesystem>
#include <string>
#include <vector>

namespace seamless {

enum class MediaClipboardStatus {
    Ok,
    Empty,
    LockFailed,
    FileReadError,
    SizeExceeded,
    FormatError,
};

struct ClipboardPayload {
    TransferContentKind kind = TransferContentKind::Text;
    std::string mimeType;
    std::string fileName;
    std::vector<uint8_t> bytes;
    std::wstring previewText;
};

struct MediaClipboardReadResult {
    MediaClipboardStatus status = MediaClipboardStatus::Empty;
    ClipboardPayload payload;
    std::wstring errorDetail;
};

// 从 Windows 剪贴板读取任意支持的内容：
// 1. 文件（CF_HDROP，如资源管理器 Ctrl+C 的 PDF/Word/PNG）；
// 2. 位图/截图（PNG 格式或 CF_DIBV5/CF_DIB，自动转码为 PNG）；
// 3. 文本（CF_UNICODETEXT）。
MediaClipboardReadResult ReadClipboardAnyContent(void* ownerHwnd);

// 将 PNG/JPEG/WebP/GIF/BMP 字节解码并写入 Windows 系统剪贴板（同时写入 CF_DIB 与 PNG 格式），不落盘。
bool WriteImageBytesToClipboard(
    void* ownerHwnd,
    const std::vector<uint8_t>& imageBytes,
    const std::string& mimeType,
    std::string& outError);

// 解析 Windows 当前用户的默认下载目录路径（FOLDERID_Downloads）。
std::filesystem::path ResolveWindowsDownloadsDir();

// 在指定目录下生成不重名的目标路径（如 report.pdf -> report (1).pdf）。
std::filesystem::path ResolveUniqueDownloadPath(
    const std::filesystem::path& dir,
    const std::string& sanitizedFileName);

// 将二进制文件（PDF/Word 等）原子落盘到默认下载目录（或指定测试目录）。
bool SaveBinaryFileToDirectory(
    const std::filesystem::path& targetDir,
    const std::string& rawFileName,
    const std::vector<uint8_t>& data,
    std::filesystem::path& outSavedPath,
    std::string& outError);

}  // namespace seamless
