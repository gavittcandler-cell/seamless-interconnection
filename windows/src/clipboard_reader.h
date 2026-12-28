#pragma once

#include <cstdint>
#include <functional>
#include <string>

namespace seamless {

enum class ClipboardReadStatus {
    Ok,
    EmptyOrNonText,
    LockFailed,
};

struct ClipboardReadResult {
    ClipboardReadStatus status = ClipboardReadStatus::EmptyOrNonText;
    std::wstring text;
    int attemptsUsed = 0;
    uint32_t lastError = 0;
};

class IClipboardReadBackend {
public:
    virtual ~IClipboardReadBackend() = default;
    // 单次尝试从系统剪贴板读取 UTF-16 文本。
    // 若 OpenClipboard 失败则返回 LockFailed；若剪贴板为空或无 CF_UNICODETEXT 返回 EmptyOrNonText。
    virtual ClipboardReadStatus TryReadUnicodeText(
        void* ownerHwnd,
        std::wstring& outText,
        uint32_t& outError) = 0;
};

class Win32ClipboardReadBackend final : public IClipboardReadBackend {
public:
    ClipboardReadStatus TryReadUnicodeText(
        void* ownerHwnd,
        std::wstring& outText,
        uint32_t& outError) override;
};

class ClipboardReader {
public:
    static constexpr int kDefaultMaxAttempts = 5;
    static constexpr uint32_t kDefaultRetryDelayMs = 20;

    explicit ClipboardReader(
        IClipboardReadBackend& backend,
        int maxAttempts = kDefaultMaxAttempts,
        uint32_t retryDelayMs = kDefaultRetryDelayMs,
        std::function<void(uint32_t)> sleepFn = nullptr);

    ClipboardReadResult ReadUnicodeText(void* ownerHwnd) const;

private:
    IClipboardReadBackend& backend_;
    int maxAttempts_;
    uint32_t retryDelayMs_;
    std::function<void(uint32_t)> sleepFn_;
};

}  // namespace seamless
