#include "recovery_guard.h"

namespace seamless {

RecoveryGuard::RecoveryGuard(uint64_t wakeDebounceMs)
    : wakeDebounceMs_(wakeDebounceMs) {}

uint64_t RecoveryGuard::RecordWakeSignal(uint64_t nowMs) {
    std::lock_guard<std::mutex> lock(mutex_);
    pendingWake_ = true;
    lastWakeMs_ = nowMs;
    return wakeDebounceMs_;
}

bool RecoveryGuard::ConsumeWakeIfDue(uint64_t nowMs) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!pendingWake_) {
        return false;
    }
    if (nowMs < lastWakeMs_ || (nowMs - lastWakeMs_) < wakeDebounceMs_) {
        return false;
    }
    pendingWake_ = false;
    return true;
}

bool RecoveryGuard::TryBeginRebuild() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (rebuildInProgress_) {
        pendingRebuild_ = true;
        return false;
    }
    rebuildInProgress_ = true;
    pendingRebuild_ = false;
    return true;
}

bool RecoveryGuard::FinishRebuild() {
    std::lock_guard<std::mutex> lock(mutex_);
    rebuildInProgress_ = false;
    if (pendingRebuild_) {
        pendingRebuild_ = false;
        return true;
    }
    return false;
}

bool RecoveryGuard::IsRebuildInProgress() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return rebuildInProgress_;
}

bool RecoveryGuard::HasPendingWake() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return pendingWake_;
}

}  // namespace seamless
