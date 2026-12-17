#pragma once

#include <string>

namespace seamless {

class AutostartManager {
public:
    static constexpr const wchar_t* kDefaultRunSubKey =
        L"Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    static constexpr const wchar_t* kDefaultValueName = L"SeamlessInterconnection";

    explicit AutostartManager(
        std::wstring runSubKey = kDefaultRunSubKey,
        std::wstring valueName = kDefaultValueName);

    bool IsEnabled() const;
    std::wstring GetRegisteredCommand() const;
    bool SetEnabled(bool enabled, const std::wstring& exePath) const;

    // 若注册表已开启自启但保存的路径与当前 exe 路径不一致，自动更新为当前路径。
    bool SyncPathIfEnabled(const std::wstring& exePath, bool* outUpdated = nullptr) const;

    static std::wstring GetCurrentExecutablePath();

private:
    std::wstring runSubKey_;
    std::wstring valueName_;
};

}  // namespace seamless
