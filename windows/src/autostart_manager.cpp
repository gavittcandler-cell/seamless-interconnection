#include "autostart_manager.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <cwchar>
#include <vector>

namespace seamless {

AutostartManager::AutostartManager(std::wstring runSubKey, std::wstring valueName)
    : runSubKey_(std::move(runSubKey)),
      valueName_(std::move(valueName)) {}

std::wstring AutostartManager::GetRegisteredCommand() const {
    HKEY key = nullptr;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, runSubKey_.c_str(), 0, KEY_QUERY_VALUE, &key) != ERROR_SUCCESS) {
        return {};
    }
    DWORD type = 0;
    DWORD sizeBytes = 0;
    LONG rc = RegQueryValueExW(key, valueName_.c_str(), nullptr, &type, nullptr, &sizeBytes);
    if (rc != ERROR_SUCCESS || (type != REG_SZ && type != REG_EXPAND_SZ) || sizeBytes <= sizeof(wchar_t)) {
        RegCloseKey(key);
        return {};
    }
    std::vector<wchar_t> buf(sizeBytes / sizeof(wchar_t) + 1, L'\0');
    rc = RegQueryValueExW(
        key,
        valueName_.c_str(),
        nullptr,
        &type,
        reinterpret_cast<BYTE*>(buf.data()),
        &sizeBytes);
    RegCloseKey(key);
    if (rc != ERROR_SUCCESS) {
        return {};
    }
    return std::wstring(buf.data());
}

bool AutostartManager::IsEnabled() const {
    return !GetRegisteredCommand().empty();
}

bool AutostartManager::SyncPathIfEnabled(const std::wstring& exePath, bool* outUpdated) const {
    if (outUpdated) {
        *outUpdated = false;
    }
    const std::wstring existing = GetRegisteredCommand();
    if (existing.empty() || exePath.empty()) {
        return true;
    }
    const std::wstring expected = L"\"" + exePath + L"\"";
    if (_wcsicmp(existing.c_str(), expected.c_str()) == 0) {
        return true;
    }
    const bool ok = SetEnabled(true, exePath);
    if (outUpdated) {
        *outUpdated = ok;
    }
    return ok;
}

bool AutostartManager::SetEnabled(bool enabled, const std::wstring& exePath) const {
    HKEY key = nullptr;
    if (RegCreateKeyExW(
            HKEY_CURRENT_USER,
            runSubKey_.c_str(),
            0,
            nullptr,
            REG_OPTION_NON_VOLATILE,
            KEY_SET_VALUE,
            nullptr,
            &key,
            nullptr) != ERROR_SUCCESS) {
        return false;
    }

    LONG rc = ERROR_SUCCESS;
    if (enabled) {
        std::wstring command = L"\"" + exePath + L"\"";
        const DWORD bytes = static_cast<DWORD>((command.size() + 1) * sizeof(wchar_t));
        rc = RegSetValueExW(
            key,
            valueName_.c_str(),
            0,
            REG_SZ,
            reinterpret_cast<const BYTE*>(command.c_str()),
            bytes);
    } else {
        rc = RegDeleteValueW(key, valueName_.c_str());
        if (rc == ERROR_FILE_NOT_FOUND) {
            rc = ERROR_SUCCESS;
        }
    }
    RegCloseKey(key);
    return rc == ERROR_SUCCESS;
}

std::wstring AutostartManager::GetCurrentExecutablePath() {
    std::vector<wchar_t> buf(MAX_PATH, L'\0');
    for (;;) {
        DWORD size = static_cast<DWORD>(buf.size());
        if (QueryFullProcessImageNameW(GetCurrentProcess(), 0, buf.data(), &size)) {
            return std::wstring(buf.data(), size);
        }
        if (GetLastError() == ERROR_INSUFFICIENT_BUFFER) {
            buf.resize(buf.size() * 2);
            continue;
        }
        break;
    }

    for (;;) {
        const DWORD copied = GetModuleFileNameW(nullptr, buf.data(), static_cast<DWORD>(buf.size()));
        if (copied == 0) {
            return {};
        }
        if (copied < buf.size() - 1) {
            return std::wstring(buf.data(), copied);
        }
        buf.resize(buf.size() * 2);
    }
}

}  // namespace seamless
