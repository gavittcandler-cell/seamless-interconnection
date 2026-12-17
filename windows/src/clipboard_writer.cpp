#include "clipboard_writer.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <cstring>

namespace seamless {

bool Win32ClipboardBackend::TryWriteUnicodeText(void* ownerHwnd, std::wstring_view text, uint32_t& outError) {
    outError = 0;
    HWND hwnd = static_cast<HWND>(ownerHwnd);
    if (!OpenClipboard(hwnd)) {
        outError = GetLastError();
        return false;
    }

    if (!EmptyClipboard()) {
        outError = GetLastError();
        CloseClipboard();
        return false;
    }

    const size_t bytes = (text.size() + 1) * sizeof(wchar_t);
    HGLOBAL hMem = GlobalAlloc(GMEM_MOVEABLE, bytes);
    if (hMem == nullptr) {
        outError = GetLastError();
        CloseClipboard();
        return false;
    }

    void* dst = GlobalLock(hMem);
    if (dst == nullptr) {
        outError = GetLastError();
        GlobalFree(hMem);
        CloseClipboard();
        return false;
    }

    if (!text.empty()) {
        std::memcpy(dst, text.data(), text.size() * sizeof(wchar_t));
    }
    static_cast<wchar_t*>(dst)[text.size()] = L'\0';
    GlobalUnlock(hMem);

    if (SetClipboardData(CF_UNICODETEXT, hMem) == nullptr) {
        outError = GetLastError();
        GlobalFree(hMem);
        CloseClipboard();
        return false;
    }

    // SetClipboardData 成功后内存所有权移交系统，不得调用 GlobalFree
    CloseClipboard();
    return true;
}

ClipboardWriter::ClipboardWriter(
    IClipboardBackend& backend,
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

ClipboardWriteResult ClipboardWriter::WriteUnicodeText(void* ownerHwnd, std::wstring_view text) const {
    ClipboardWriteResult res{};
    for (int attempt = 1; attempt <= maxAttempts_; ++attempt) {
        res.attemptsUsed = attempt;
        uint32_t err = 0;
        if (backend_.TryWriteUnicodeText(ownerHwnd, text, err)) {
            res.success = true;
            res.lastError = 0;
            return res;
        }
        res.lastError = err;
        if (attempt < maxAttempts_ && retryDelayMs_ > 0) {
            sleepFn_(retryDelayMs_);
        }
    }
    res.success = false;
    return res;
}

}  // namespace seamless
