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

enum class SendTextResultKind {
    Success,
    NotConnected,
    Busy,
    Empty,
    PayloadTooLarge,
    NotifyFailed,
    PeerWriteFailed,
    AckTimeout,
    Disconnected,
};

struct SendTextOutcome {
    SendTextResultKind kind = SendTextResultKind::NotConnected;
    size_t rawBytes = 0;
    std::wstring preview;
    std::wstring detail;
};

struct BleServerCallbacks {
    // 收到手机端写入的原始 UTF-8 字节流；返回 true 表示成功写入剪贴板。
    std::function<bool(const std::vector<uint8_t>& rawUtf8)> onTextWritten;
    // 收到手机端写入的扩展控制信令（如 P2P_REQUEST 0x10 / P2P_CLOSE 0x13）。
    std::function<void(uint8_t msgType, const std::vector<uint8_t>& payload)> onControlMessageReceived;
    // 状态变化通知（供托盘更新状态行与图标颜色）。
    std::function<void(const BleStatusSnapshot& status)> onStatusChanged;
    // 电脑 -> 手机反向文本发送完成回调（含端到端回执结果）。
    std::function<void(const SendTextOutcome& outcome)> onSendTextFinished;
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

    // 通过 BLE Notify 将 UTF-8 文本分片投送至当前已连接手机，并等待应用层写入回执。
    void RequestSendText(std::vector<uint8_t> rawUtf8, std::wstring preview);

    // 通过 BLE Notify 发送 P2P 控制信令（0x11 READY / 0x12 REJECT / 0x13 CLOSE），不占用文本回执槽。
    void RequestSendControlMessage(uint8_t msgType, std::vector<uint8_t> payload);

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
        MaxPduChanged,
        SendText,
        SendControl,
        AckReceived,
        DeviceChanged,
        Shutdown,
    };

    struct Command {
        CommandType type = CommandType::StartOrRebuild;
        std::string reason;
        std::wstring deviceId;
        uint16_t maxPduSize = 23;
        bool linkConnected = false;
        uint8_t controlMsgType = 0;
        std::vector<uint8_t> payload;
        std::wstring preview;
        uint16_t ackedMsgId = 0;
        uint8_t ackResultCode = 0;
    };

    void EnqueueCommand(Command cmd);
    void WorkerLoop();
    void EmitStatus(BleStatusKind kind, std::wstring text);
    void EmitSendResult(SendTextOutcome outcome);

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
