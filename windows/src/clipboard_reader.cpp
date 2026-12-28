#include "clipboard_reader.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

namespace seamless {

ClipboardReadStatus Win32ClipboardReadBackend::TryReadUnicodeText(
    void* ownerHwnd,
    std::wstring& outText,
    uint32_t& outError) {
    outText.clear();
    outError = 0;
    HWND hwnd = static_cast<HWND>(ownerHwnd);
    if (!OpenClipboard(hwnd)) {
        outError = GetLastError();
        return ClipboardReadStatus::LockFailed;
    }

    if (!IsClipboardFormatAvailable(CF_UNICODETEXT)) {
        CloseClipboard();
        return ClipboardReadStatus::EmptyOrNonText;
    }

    HANDLE hData = GetClipboardData(CF_UNICODETEXT);
    if (hData == nullptr) {
        outError = GetLastError();
        CloseClipboard();
        return ClipboardReadStatus::EmptyOrNonText;
    }

    const auto* raw = static_cast<const wchar_t*>(GlobalLock(hData));
    if (raw == nullptr) {
        outError = GetLastError();
        CloseClipboard();
        return ClipboardReadStatus::LockFailed;
    }

    outText.assign(raw);
    GlobalUnlock(hData);
    CloseClipboard();

    if (outText.empty()) {
        return ClipboardReadStatus::EmptyOrNonText;
    }
    return ClipboardReadStatus::Ok;
}

ClipboardReader::ClipboardReader(
    IClipboardReadBackend& backend,
    int maxAttempts,
    uint32_t retryDelayMs,
    std::function<void(uint32_t)> sleepFn)
    : backend_(backend),
      maxAttempts_(maxAttempts < 1 ? 1 : maxAttempts),
      retryDelayMs_(retryDelayMs),
      sleepFn_(std::move(sleepFn)) {
    if (!sleepFn_) {
        sleepFn_ = [](uint32_t ms) { Sleep(ms); };
    }
}

ClipboardReadResult ClipboardReader::ReadUnicodeText(void* ownerHwnd) const {
    ClipboardReadResult res{};
    for (int attempt = 1; attempt <= maxAttempts_; ++attempt) {
        res.attemptsUsed = attempt;
        std::wstring text;
        uint32_t err = 0;
        const auto status = backend_.TryReadUnicodeText(ownerHwnd, text, err);
        res.status = status;
        res.lastError = err;
        if (status == ClipboardReadStatus::Ok) {
            res.text = std::move(text);
            res.lastError = 0;
            return res;
        }
        if (status == ClipboardReadStatus::EmptyOrNonText) {
            return res;
        }
        if (attempt < maxAttempts_ && retryDelayMs_ > 0) {
            sleepFn_(retryDelayMs_);
        }
    }
    return res;
}

}  // namespace seamless
