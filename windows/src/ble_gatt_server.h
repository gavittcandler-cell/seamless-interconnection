#pragma once

#include "recovery_guard.h"
#include "rolling_logger.h"

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace seamless {

enum class BleStatusKind {
    Starting,
    BluetoothOff,
    NoAdapter,
    Rebuilding,
    ResettingRadio,
    Advertising,
    Connected,
    Error,
};

struct BleStatusSnapshot {
    BleStatusKind kind = BleStatusKind::Starting;
    std::wstring displayText = L"正在初始化 BLE 服务...";
};

struct BleServerCallbacks {
    // 收到手机端写入的原始 UTF-8 字节流；返回 true 表示成功写入剪贴板。
    std::function<bool(const std::vector<uint8_t>& rawUtf8)> onTextWritten;
    // 状态变化通知（供托盘更新状态行与图标颜色）。
    std::function<void(const BleStatusSnapshot& status)> onStatusChanged;
};

class BleGattServer {
public:
    BleGattServer(RollingLogger& logger, RecoveryGuard& recoveryGuard, BleServerCallbacks callbacks);
    ~BleGattServer();

    BleGattServer(const BleGattServer&) = delete;
    BleGattServer& operator=(const BleGattServer&) = delete;

    void Start();
    void Stop();

    // 重建 0xFFF0/0xFFF1 服务并重开广播，绝不触碰电脑蓝牙总开关。
    void RequestRestartService(const std::string& reason);

    // 仅由托盘右键「重置电脑蓝牙」手动触发：关蓝牙 2s -> 重开 -> 重建服务。
    void RequestResetBluetoothRadio();

    // 硬件设备变化（如 USB 蓝牙适配器重新插拔）时尝试重新绑定蓝牙适配器。
    void NotifyDeviceChange();

private:
    enum class CommandType {
        StartOrRebuild,
        RestartService,
        ResetBluetoothRadio,
        RadioTurnedOff,
        RadioTurnedOn,
        AdvertisementStarted,
        EnsureAdvertising,
        ResolveConnectedClient,
        LinkStateChanged,
        DeviceChanged,
        Shutdown,
    };

    struct Command {
        CommandType type = CommandType::StartOrRebuild;
        std::string reason;
        std::wstring deviceId;
        uint16_t maxPduSize = 23;
        bool linkConnected = false;
    };

    void EnqueueCommand(Command cmd);
    void WorkerLoop();
    void EmitStatus(BleStatusKind kind, std::wstring text);

    struct Impl;
    std::unique_ptr<Impl> impl_;

    RollingLogger& logger_;
    RecoveryGuard& recoveryGuard_;
    BleServerCallbacks callbacks_;

    std::mutex queueMutex_;
    std::condition_variable queueCv_;
    std::deque<Command> queue_;
    std::atomic<bool> stopping_{false};
    std::atomic<bool> suppressRadioEvents_{false};
    std::thread worker_;
};

}  // namespace seamless
