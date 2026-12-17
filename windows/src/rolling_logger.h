#pragma once

#include <cstdint>
#include <filesystem>
#include <mutex>
#include <string_view>

namespace seamless {

class RollingLogger {
public:
    static constexpr uint64_t kDefaultMaxBytes = 2ull * 1024ull * 1024ull;  // 2 MB

    explicit RollingLogger(std::filesystem::path logFilePath, uint64_t maxBytes = kDefaultMaxBytes);

    void Info(std::string_view message);
    void Warn(std::string_view message);
    void Error(std::string_view message);
    void Log(std::string_view level, std::string_view message);

    const std::filesystem::path& LogFilePath() const { return logFilePath_; }
    std::filesystem::path BackupFilePath() const;

private:
    void RotateIfNeededLocked(uint64_t incomingBytes);

    std::filesystem::path logFilePath_;
    uint64_t maxBytes_;
    mutable std::mutex mutex_;
};

}  // namespace seamless
