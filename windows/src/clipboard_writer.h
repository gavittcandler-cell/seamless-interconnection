#pragma once

#include <cstdint>
#include <functional>
#include <string_view>

namespace seamless {

struct ClipboardWriteResult {
    bool success = false;
    int attemptsUsed = 0;
    uint32_t lastError = 0;
};

class IClipboardBackend {
public:
    virtual ~IClipboardBackend() = default;
    // 单次尝试将 UTF-16 文本写入系统剪贴板；失败时返回 false 并通过 outError 返回系统错误码。
    virtual bool TryWriteUnicodeText(void* ownerHwnd, std::wstring_view text, uint32_t& outError) = 0;
};

class Win32ClipboardBackend final : public IClipboardBackend {
public:
    bool TryWriteUnicodeText(void* ownerHwnd, std::wstring_view text, uint32_t& outError) override;
};

class ClipboardWriter {
public:
    static constexpr int kDefaultMaxAttempts = 5;
    static constexpr uint32_t kDefaultRetryDelayMs = 20;

    explicit ClipboardWriter(
        IClipboardBackend& backend,
        int maxAttempts = kDefaultMaxAttempts,
        uint32_t retryDelayMs = kDefaultRetryDelayMs,
        std::function<void(uint32_t)> sleepFn = nullptr);

    ClipboardWriteResult WriteUnicodeText(void* ownerHwnd, std::wstring_view text) const;

private:
    IClipboardBackend& backend_;
    int maxAttempts_;
    uint32_t retryDelayMs_;
    std::function<void(uint32_t)> sleepFn_;
};

}  // namespace seamless
