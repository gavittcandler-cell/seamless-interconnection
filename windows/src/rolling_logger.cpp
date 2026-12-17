#include "rolling_logger.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <cstdio>
#include <fstream>
#include <string>

namespace seamless {

namespace {

std::string CurrentTimestamp() {
    SYSTEMTIME st{};
    GetLocalTime(&st);
    char buf[32];
    std::snprintf(
        buf,
        sizeof(buf),
        "%04u-%02u-%02u %02u:%02u:%02u.%03u",
        st.wYear,
        st.wMonth,
        st.wDay,
        st.wHour,
        st.wMinute,
        st.wSecond,
        st.wMilliseconds);
    return std::string(buf);
}

}  // namespace

RollingLogger::RollingLogger(std::filesystem::path logFilePath, uint64_t maxBytes)
    : logFilePath_(std::move(logFilePath)),
      maxBytes_(maxBytes == 0 ? kDefaultMaxBytes : maxBytes) {}

std::filesystem::path RollingLogger::BackupFilePath() const {
    return std::filesystem::path(logFilePath_.wstring() + L".1");
}

void RollingLogger::Info(std::string_view message) {
    Log("INFO", message);
}

void RollingLogger::Warn(std::string_view message) {
    Log("WARN", message);
}

void RollingLogger::Error(std::string_view message) {
    Log("ERROR", message);
}

void RollingLogger::Log(std::string_view level, std::string_view message) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::error_code ec;
    if (logFilePath_.has_parent_path()) {
        std::filesystem::create_directories(logFilePath_.parent_path(), ec);
    }

    std::string line;
    line.reserve(message.size() + 48);
    line.push_back('[');
    line.append(CurrentTimestamp());
    line.append("] [");
    line.append(level);
    line.append("] ");
    line.append(message);
    line.push_back('\n');

    RotateIfNeededLocked(static_cast<uint64_t>(line.size()));

    std::ofstream out(logFilePath_, std::ios::out | std::ios::app | std::ios::binary);
    if (out.is_open()) {
        out.write(line.data(), static_cast<std::streamsize>(line.size()));
        out.flush();
    }
}

void RollingLogger::RotateIfNeededLocked(uint64_t incomingBytes) {
    std::error_code ec;
    if (!std::filesystem::exists(logFilePath_, ec)) {
        return;
    }
    const uint64_t currentSize = std::filesystem::file_size(logFilePath_, ec);
    if (ec || currentSize + incomingBytes <= maxBytes_) {
        return;
    }
    const auto backup = BackupFilePath();
    MoveFileExW(logFilePath_.c_str(), backup.c_str(), MOVEFILE_REPLACE_EXISTING);
}

}  // namespace seamless
