#include "content_validator.h"
#include "frame_reassembler.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <bcrypt.h>

#include <algorithm>
#include <cctype>
#include <cstring>

namespace seamless {

namespace {

std::string ToLowerAscii(std::string s) {
    std::transform(s.begin(), s.end(), s.begin(), [](unsigned char c) {
        return static_cast<char>(std::tolower(c));
    });
    return s;
}

std::string ExtractExtensionLower(const std::string& fileName) {
    const size_t dot = fileName.rfind('.');
    if (dot == std::string::npos || dot + 1 >= fileName.size()) {
        return {};
    }
    return ToLowerAscii(fileName.substr(dot + 1));
}

bool HasPrefix(const std::vector<uint8_t>& data, const uint8_t* sig, size_t sigLen) {
    return data.size() >= sigLen && std::memcmp(data.data(), sig, sigLen) == 0;
}

bool IsPngMagic(const std::vector<uint8_t>& data) {
    static constexpr uint8_t kSig[8] = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
    return HasPrefix(data, kSig, sizeof(kSig));
}

bool IsJpegMagic(const std::vector<uint8_t>& data) {
    static constexpr uint8_t kSig[3] = {0xFF, 0xD8, 0xFF};
    return HasPrefix(data, kSig, sizeof(kSig));
}

bool IsGifMagic(const std::vector<uint8_t>& data) {
    static constexpr uint8_t kSig87[6] = {'G', 'I', 'F', '8', '7', 'a'};
    static constexpr uint8_t kSig89[6] = {'G', 'I', 'F', '8', '9', 'a'};
    return HasPrefix(data, kSig87, sizeof(kSig87)) || HasPrefix(data, kSig89, sizeof(kSig89));
}

bool IsWebpMagic(const std::vector<uint8_t>& data) {
    if (data.size() < 12) return false;
    return std::memcmp(data.data(), "RIFF", 4) == 0 && std::memcmp(data.data() + 8, "WEBP", 4) == 0;
}

bool IsBmpMagic(const std::vector<uint8_t>& data) {
    return data.size() >= 2 && data[0] == 'B' && data[1] == 'M';
}

bool IsPdfMagic(const std::vector<uint8_t>& data) {
    // PDF 规范允许 %PDF- 出现在文件头前 1024 字节内
    const size_t searchLen = std::min<size_t>(data.size(), 1024);
    if (searchLen < 5) return false;
    for (size_t i = 0; i + 5 <= searchLen; ++i) {
        if (std::memcmp(data.data() + i, "%PDF-", 5) == 0) {
            return true;
        }
    }
    return false;
}

bool IsZipMagic(const std::vector<uint8_t>& data) {
    static constexpr uint8_t kPk34[4] = {0x50, 0x4B, 0x03, 0x04};
    static constexpr uint8_t kPk56[4] = {0x50, 0x4B, 0x05, 0x06};
    return HasPrefix(data, kPk34, sizeof(kPk34)) || HasPrefix(data, kPk56, sizeof(kPk56));
}

bool IsOle2Magic(const std::vector<uint8_t>& data) {
    static constexpr uint8_t kSig[8] = {0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1};
    return HasPrefix(data, kSig, sizeof(kSig));
}

std::string DetectImageMimeByMagic(const std::vector<uint8_t>& data) {
    if (IsPngMagic(data)) return "image/png";
    if (IsJpegMagic(data)) return "image/jpeg";
    if (IsWebpMagic(data)) return "image/webp";
    if (IsGifMagic(data)) return "image/gif";
    if (IsBmpMagic(data)) return "image/bmp";
    return {};
}

bool IsValidUtf8(const std::vector<uint8_t>& data) {
    size_t i = 0;
    const size_t n = data.size();
    while (i < n) {
        const uint8_t c = data[i];
        if (c <= 0x7F) {
            ++i;
        } else if ((c & 0xE0) == 0xC0) {
            if (i + 1 >= n || (data[i + 1] & 0xC0) != 0x80 || c < 0xC2) return false;
            i += 2;
        } else if ((c & 0xF0) == 0xE0) {
            if (i + 2 >= n || (data[i + 1] & 0xC0) != 0x80 || (data[i + 2] & 0xC0) != 0x80) return false;
            if (c == 0xE0 && data[i + 1] < 0xA0) return false;
            if (c == 0xED && data[i + 1] >= 0xA0) return false;
            i += 3;
        } else if ((c & 0xF8) == 0xF0) {
            if (i + 3 >= n || (data[i + 1] & 0xC0) != 0x80 || (data[i + 2] & 0xC0) != 0x80 ||
                (data[i + 3] & 0xC0) != 0x80) return false;
            if (c == 0xF0 && data[i + 1] < 0x90) return false;
            if (c > 0xF4 || (c == 0xF4 && data[i + 1] > 0x8F)) return false;
            i += 4;
        } else {
            return false;
        }
    }
    return true;
}

}  // namespace

TransferChannel SelectTransferChannel(TransferContentKind kind, size_t payloadBytes) {
    if (kind == TransferContentKind::Text && payloadBytes > 0 && payloadBytes <= kMaxMessageBytes) {
        return TransferChannel::Ble;
    }
    return TransferChannel::P2p;
}

bool ComputeSha256(const uint8_t* data, size_t len, std::array<uint8_t, kP2pSha256Size>& outHash) {
    outHash.fill(0);
    BCRYPT_ALG_HANDLE hAlg = nullptr;
    BCRYPT_HASH_HANDLE hHash = nullptr;
    bool ok = false;

    if (BCryptOpenAlgorithmProvider(&hAlg, BCRYPT_SHA256_ALGORITHM, nullptr, 0) == 0) {
        if (BCryptCreateHash(hAlg, &hHash, nullptr, 0, nullptr, 0, 0) == 0) {
            NTSTATUS st = 0;
            if (len > 0 && data != nullptr) {
                st = BCryptHashData(hHash, const_cast<PUCHAR>(data), static_cast<ULONG>(len), 0);
            }
            if (st == 0 && BCryptFinishHash(hHash, outHash.data(), static_cast<ULONG>(outHash.size()), 0) == 0) {
                ok = true;
            }
            BCryptDestroyHash(hHash);
        }
        BCryptCloseAlgorithmProvider(hAlg, 0);
    }
    return ok;
}

bool GenerateSecureRandomBytes(uint8_t* dst, size_t len) {
    if (!dst || len == 0) return false;
    return BCryptGenRandom(nullptr, dst, static_cast<ULONG>(len), BCRYPT_USE_SYSTEM_PREFERRED_RNG) == 0;
}

std::string SanitizeFileName(const std::string& rawName, const std::string& fallbackName) {
    std::string base = rawName;
    const size_t slashPos = base.find_last_of("/\\");
    if (slashPos != std::string::npos) {
        base = base.substr(slashPos + 1);
    }

    std::string clean;
    clean.reserve(base.size());
    for (unsigned char c : base) {
        if (c < 0x20 || c == '<' || c == '>' || c == ':' || c == '"' ||
            c == '/' || c == '\\' || c == '|' || c == '?' || c == '*') {
            clean.push_back('_');
        } else {
            clean.push_back(static_cast<char>(c));
        }
    }

    // 去除首尾空白与末尾点号（Windows 文件系统禁止末尾点）
    while (!clean.empty() && (clean.front() == ' ' || clean.front() == '.')) {
        clean.erase(clean.begin());
    }
    while (!clean.empty() && (clean.back() == ' ' || clean.back() == '.')) {
        clean.pop_back();
    }

    if (clean.empty() || clean == "." || clean == "..") {
        return fallbackName;
    }
    if (clean.size() > 180) {
        const size_t dot = clean.rfind('.');
        if (dot != std::string::npos && clean.size() - dot <= 16) {
            clean = clean.substr(0, 180 - (clean.size() - dot)) + clean.substr(dot);
        } else {
            clean.resize(180);
        }
    }
    return clean;
}

bool IsImageFileExtension(const std::string& fileName) {
    const std::string ext = ExtractExtensionLower(fileName);
    return ext == "png" || ext == "jpg" || ext == "jpeg" || ext == "webp" || ext == "gif" || ext == "bmp";
}

std::string InferMimeFromExtension(const std::string& fileName) {
    const std::string ext = ExtractExtensionLower(fileName);
    if (ext == "png") return "image/png";
    if (ext == "jpg" || ext == "jpeg") return "image/jpeg";
    if (ext == "webp") return "image/webp";
    if (ext == "gif") return "image/gif";
    if (ext == "bmp") return "image/bmp";
    if (ext == "pdf") return "application/pdf";
    if (ext == "docx") return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    if (ext == "doc") return "application/msword";
    if (ext == "xlsx") return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    if (ext == "xls") return "application/vnd.ms-excel";
    if (ext == "pptx") return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
    if (ext == "ppt") return "application/vnd.ms-powerpoint";
    if (ext == "zip") return "application/zip";
    if (ext == "txt") return "text/plain";
    return "application/octet-stream";
}

ContentValidationResult ValidateTransferContent(
    TransferContentKind declaredKind,
    const std::string& declaredMime,
    const std::string& declaredFileName,
    const std::vector<uint8_t>& data) {
    ContentValidationResult res;
    res.resolvedKind = declaredKind;

    if (data.empty()) {
        res.errorMessage = "传输内容为空";
        return res;
    }
    if (data.size() > kP2pMaxPayloadBytes) {
        res.errorMessage = "传输内容超过 100 MB 上限";
        return res;
    }

    const std::string lowerMime = ToLowerAscii(declaredMime);
    const std::string ext = ExtractExtensionLower(declaredFileName);

    if (declaredKind == TransferContentKind::Text) {
        if (!IsValidUtf8(data)) {
            res.errorMessage = "文本内容包含非法 UTF-8 编码";
            return res;
        }
        res.valid = true;
        res.resolvedKind = TransferContentKind::Text;
        res.resolvedMime = "text/plain; charset=utf-8";
        res.sanitizedFileName = SanitizeFileName(declaredFileName, "clipboard.txt");
        return res;
    }

    const std::string magicImgMime = DetectImageMimeByMagic(data);
    if (declaredKind == TransferContentKind::Image) {
        if (magicImgMime.empty()) {
            res.errorMessage = "图片格式校验失败（魔数不匹配 PNG/JPEG/WebP/GIF/BMP）";
            return res;
        }
        res.valid = true;
        res.resolvedKind = TransferContentKind::Image;
        res.resolvedMime = magicImgMime;
        std::string fallbackExt = "png";
        if (magicImgMime == "image/jpeg") fallbackExt = "jpg";
        else if (magicImgMime == "image/webp") fallbackExt = "webp";
        else if (magicImgMime == "image/gif") fallbackExt = "gif";
        else if (magicImgMime == "image/bmp") fallbackExt = "bmp";
        res.sanitizedFileName = SanitizeFileName(declaredFileName, "clipboard." + fallbackExt);
        return res;
    }

    // TransferContentKind::File：若实际是标准图片，仍按图片归类以便保留在剪贴板中
    if (!magicImgMime.empty() && (lowerMime.rfind("image/", 0) == 0 || IsImageFileExtension(declaredFileName))) {
        res.valid = true;
        res.resolvedKind = TransferContentKind::Image;
        res.resolvedMime = magicImgMime;
        res.sanitizedFileName = SanitizeFileName(declaredFileName, "image.png");
        return res;
    }

    // 针对 PDF / Word / Office 文档执行严格魔数校验
    if (ext == "pdf" || lowerMime == "application/pdf") {
        if (!IsPdfMagic(data)) {
            res.errorMessage = "PDF 文件头校验失败（缺少 %PDF- 签名）";
            return res;
        }
        res.resolvedMime = "application/pdf";
    } else if (ext == "docx" || ext == "xlsx" || ext == "pptx" || ext == "zip" ||
               lowerMime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ||
               lowerMime == "application/zip") {
        if (!IsZipMagic(data)) {
            res.errorMessage = "Office/ZIP 文件头校验失败（缺少 PK 签名）";
            return res;
        }
        res.resolvedMime = lowerMime.empty() ? InferMimeFromExtension(declaredFileName) : declaredMime;
    } else if (ext == "doc" || ext == "xls" || ext == "ppt" || lowerMime == "application/msword") {
        // 旧版 .doc 既可能是 OLE2 二进制，也可能是 RTF ({\rtf) 或 DOCX 重命名
        const bool isRtf = data.size() >= 5 && std::memcmp(data.data(), "{\\rtf", 5) == 0;
        if (!IsOle2Magic(data) && !isRtf && !IsZipMagic(data)) {
            res.errorMessage = "Word (.doc) 文件头校验失败";
            return res;
        }
        res.resolvedMime = lowerMime.empty() ? InferMimeFromExtension(declaredFileName) : declaredMime;
    } else {
        res.resolvedMime = lowerMime.empty() ? InferMimeFromExtension(declaredFileName) : declaredMime;
    }

    res.valid = true;
    res.resolvedKind = TransferContentKind::File;
    res.sanitizedFileName = SanitizeFileName(declaredFileName, "received_file.bin");
    return res;
}

}  // namespace seamless
