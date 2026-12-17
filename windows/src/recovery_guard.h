#pragma once

#include <cstdint>
#include <mutex>

namespace seamless {

// 负责两类状态防抖与防重入控制：
// 1. Modern Standby 唤醒防抖：短时间内连续收到 PBT_APMRESUMEAUTOMATIC / PBT_APMRESUMESUSPEND 时，
//    合并为单次延迟重建（默认 1500ms）；
// 2. 重建防重入：正在重建服务期间若又收到新的重建请求（如蓝牙刚重开或再次唤醒），
//    不并发重叠重建，而是记下待补做标记，在当前重建完成后再串行补跑一次。
class RecoveryGuard {
public:
    static constexpr uint64_t kDefaultWakeDebounceMs = 1500;

    explicit RecoveryGuard(uint64_t wakeDebounceMs = kDefaultWakeDebounceMs);

    // 记录一次唤醒事件，返回应延后触发的毫秒数（恒为 wakeDebounceMs_）。
    uint64_t RecordWakeSignal(uint64_t nowMs);

    // 定时器触发时判断防抖窗口是否已到；若已到则消费本次挂起唤醒并返回 true。
    bool ConsumeWakeIfDue(uint64_t nowMs);

    // 尝试开始一轮重建；若已有重建在途则置 pendingRebuild 并返回 false。
    bool TryBeginRebuild();

    // 标记当前重建结束；返回 true 表示在途期间又收到了新请求，需要再补跑一轮。
    bool FinishRebuild();

    bool IsRebuildInProgress() const;
    bool HasPendingWake() const;

private:
    uint64_t wakeDebounceMs_;
    mutable std::mutex mutex_;
    bool pendingWake_ = false;
    uint64_t lastWakeMs_ = 0;
    bool rebuildInProgress_ = false;
    bool pendingRebuild_ = false;
};

}  // namespace seamless
