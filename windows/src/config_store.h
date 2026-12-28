#pragma once

#include <cstdint>
#include <filesystem>

namespace seamless {

struct AppConfig {
    bool notifyOnClipboard = true;
    uint32_t sendHotkeyModifiers = 0;  // Win32 MOD_ALT/MOD_CONTROL/MOD_SHIFT/MOD_WIN，0 表示未设置
    uint32_t sendHotkeyVk = 0;         // Win32 Virtual-Key，0 表示未设置

    bool HasSendHotkey() const {
        return sendHotkeyModifiers != 0 && sendHotkeyVk != 0;
    }
};

class ConfigStore {
public:
    explicit ConfigStore(std::filesystem::path filePath);

    AppConfig Load() const;
    bool Save(const AppConfig& config) const;

    const std::filesystem::path& FilePath() const { return filePath_; }

private:
    std::filesystem::path filePath_;
};

// 返回 %LOCALAPPDATA%\SeamlessInterconnection 目录路径（自动创建目录）。
std::filesystem::path GetDefaultAppDataDir();

}  // namespace seamless
