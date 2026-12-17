#pragma once

#include <string>

namespace seamless {

class SingleInstanceGuard {
public:
    explicit SingleInstanceGuard(const std::wstring& mutexName);
    ~SingleInstanceGuard();

    SingleInstanceGuard(const SingleInstanceGuard&) = delete;
    SingleInstanceGuard& operator=(const SingleInstanceGuard&) = delete;

    // true 表示本进程成功占有唯一实例锁；false 表示已有另一个实例正在运行或创建失败。
    bool Acquired() const { return acquired_; }
    bool AlreadyRunning() const { return alreadyRunning_; }

private:
    void* handle_ = nullptr;
    bool acquired_ = false;
    bool alreadyRunning_ = false;
};

}  // namespace seamless
