#pragma once

#include <filesystem>

namespace seamless {

struct AppConfig {
    bool notifyOnClipboard = true;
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
