#pragma once

#include "p2p_protocol.h"

#include <array>
#include <cstdint>
#include <string>
#include <vector>

namespace seamless {

enum class TransferChannel {
    Ble,
    P2p,
};

struct ContentValidationResult {
    bool valid = false;
    TransferContentKind resolvedKind = TransferContentKind::File;
    std::string resolvedMime;
    std::string sanitizedFileName;
    std::string errorMessage;
};

// 自动通道决策：<= 16 KB 纯文本走 BLE，其余（大文本、图片、PDF/Word 等二进制文件）自动切换 P2P。
TransferChannel SelectTransferChannel(TransferContentKind kind, size_t payloadBytes);

// 计算 SHA-256 摘要（基于 Windows BCrypt）
bool ComputeSha256(const uint8_t* data, size_t len, std::array<uint8_t, kP2pSha256Size>& outHash);

// 生成密码学安全随机字节（用于 P2P 一次性 authToken）
bool GenerateSecureRandomBytes(uint8_t* dst, size_t len);

// 清理文件名：去除路径穿越、盘符与非法字符，保证落盘安全
std::string SanitizeFileName(const std::string& rawName, const std::string& fallbackName);

// 根据魔数与扩展名推断并校验传输内容格式（PNG/JPEG/GIF/WebP/BMP/PDF/DOCX/DOC/TEXT/通用文件）
ContentValidationResult ValidateTransferContent(
    TransferContentKind declaredKind,
    const std::string& declaredMime,
    const std::string& declaredFileName,
    const std::vector<uint8_t>& data);

// 根据扩展名判断是否为常见图片文件（用于剪贴板 CF_HDROP 归类：图片走剪贴板，文档走下载目录）
bool IsImageFileExtension(const std::string& fileName);

// 根据扩展名推断标准 MIME 类型
std::string InferMimeFromExtension(const std::string& fileName);

}  // namespace seamless
