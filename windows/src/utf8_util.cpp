#include "utf8_util.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <limits>

namespace seamless {

namespace {

inline bool IsHighSurrogate(wchar_t ch) {
    return ch >= 0xD800 && ch <= 0xDBFF;
}

inline bool IsLowSurrogate(wchar_t ch) {
    return ch >= 0xDC00 && ch <= 0xDFFF;
}

}  // namespace

std::wstring Utf8BytesToWide(const uint8_t* data, size_t size) {
    if (data == nullptr || size == 0) {
        return {};
    }
    if (size > static_cast<size_t>((std::numeric_limits<int>::max)())) {
        size = static_cast<size_t>((std::numeric_limits<int>::max)());
    }
    // 不传 MB_ERR_INVALID_CHARS：Windows MultiByteToWideChar 会将非法字节自动替换为 U+FFFD
    const int needed = MultiByteToWideChar(
        CP_UTF8,
        0,
        reinterpret_cast<const char*>(data),
        static_cast<int>(size),
        nullptr,
        0);
    if (needed <= 0) {
        return {};
    }
    std::wstring result(static_cast<size_t>(needed), L'\0');
    const int written = MultiByteToWideChar(
        CP_UTF8,
        0,
        reinterpret_cast<const char*>(data),
        static_cast<int>(size),
        result.data(),
        needed);
    if (written <= 0) {
        return {};
    }
    result.resize(static_cast<size_t>(written));
    return result;
}

std::wstring Utf8ToWide(std::string_view utf8) {
    return Utf8BytesToWide(
        reinterpret_cast<const uint8_t*>(utf8.data()),
        utf8.size());
}

std::string WideToUtf8(std::wstring_view wide) {
    if (wide.empty()) {
        return {};
    }
    const int needed = WideCharToMultiByte(
        CP_UTF8,
        0,
        wide.data(),
        static_cast<int>(wide.size()),
        nullptr,
        0,
        nullptr,
        nullptr);
    if (needed <= 0) {
        return {};
    }
    std::string result(static_cast<size_t>(needed), '\0');
    const int written = WideCharToMultiByte(
        CP_UTF8,
        0,
        wide.data(),
        static_cast<int>(wide.size()),
        result.data(),
        needed,
        nullptr,
        nullptr);
    if (written <= 0) {
        return {};
    }
    result.resize(static_cast<size_t>(written));
    return result;
}

std::wstring BuildNotificationPreview(std::wstring_view wide, size_t maxCodePoints) {
    std::wstring out;
    out.reserve((wide.size() < maxCodePoints + 4) ? wide.size() + 2 : maxCodePoints + 4);

    size_t codePoints = 0;
    size_t i = 0;
    bool truncated = false;
    while (i < wide.size()) {
        if (codePoints >= maxCodePoints) {
            truncated = true;
            break;
        }
        wchar_t ch = wide[i];
        if (ch == L'\r' || ch == L'\n' || ch == L'\t') {
            out.push_back(L' ');
            ++i;
            ++codePoints;
            continue;
        }
        if (IsHighSurrogate(ch) && i + 1 < wide.size() && IsLowSurrogate(wide[i + 1])) {
            out.push_back(ch);
            out.push_back(wide[i + 1]);
            i += 2;
            ++codePoints;
            continue;
        }
        out.push_back(ch);
        ++i;
        ++codePoints;
    }
    if (truncated) {
        out.push_back(L'\u2026');  // …
    }
    return out;
}

}  // namespace seamless
