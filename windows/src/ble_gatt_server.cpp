#include "ble_gatt_server.h"
#include "frame_reassembler.h"
#include "utf8_util.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <winrt/Windows.Devices.Bluetooth.GenericAttributeProfile.h>
#include <winrt/Windows.Devices.Bluetooth.h>
#include <winrt/Windows.Devices.Radios.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Storage.Streams.h>

#include <algorithm>
#include <chrono>
#include <random>
#include <sstream>

namespace seamless {

namespace {

using namespace winrt;
using namespace winrt::Windows::Devices::Bluetooth;
using namespace winrt::Windows::Devices::Bluetooth::GenericAttributeProfile;
using namespace winrt::Windows::Devices::Radios;
using namespace winrt::Windows::Storage::Streams;

// 项目专用 128-bit Service UUID: 9f6a4c10-3b7e-4d28-9a51-6e8b2c4f7a01
constexpr guid kServiceUuid{
    0x9f6a4c10, 0x3b7e, 0x4d28, {0x9a, 0x51, 0x6e, 0x8b, 0x2c, 0x4f, 0x7a, 0x01}};

// 项目专用 128-bit Characteristic UUID: 9f6a4c11-3b7e-4d28-9a51-6e8b2c4f7a01
constexpr guid kCharUuid{
    0x9f6a4c11, 0x3b7e, 0x4d28, {0x9a, 0x51, 0x6e, 0x8b, 0x2c, 0x4f, 0x7a, 0x01}};

IBuffer BytesToBuffer(const uint8_t* data, size_t size) {
    DataWriter writer;
    if (size > 0) {
        writer.WriteBytes(array_view<uint8_t const>(data, data + size));
    }
    return writer.DetachBuffer();
}

std::vector<uint8_t> BufferToBytes(IBuffer const& buffer) {
    if (!buffer || buffer.Length() == 0) {
        return {};
    }
    DataReader reader = DataReader::FromBuffer(buffer);
    std::vector<uint8_t> out(buffer.Length());
    reader.ReadBytes(out);
    return out;
}

const char* BluetoothErrorName(BluetoothError err) {
    switch (err) {
        case BluetoothError::Success: return "Success";
        case BluetoothError::RadioNotAvailable: return "RadioNotAvailable";
        case BluetoothError::ResourceInUse: return "ResourceInUse";
        case BluetoothError::DeviceNotConnected: return "DeviceNotConnected";
        case BluetoothError::OtherError: return "OtherError";
        case BluetoothError::DisabledByPolicy: return "DisabledByPolicy";
        case BluetoothError::NotSupported: return "NotSupported";
        case BluetoothError::DisabledByUser: return "DisabledByUser";
        case BluetoothError::ConsentRequired: return "ConsentRequired";
        case BluetoothError::TransportNotSupported: return "TransportNotSupported";
        default: return "Unknown";
    }
}

const char* AdvStatusName(GattServiceProviderAdvertisementStatus status) {
    switch (status) {
        case GattServiceProviderAdvertisementStatus::Created: return "Created";
        case GattServiceProviderAdvertisementStatus::Stopped: return "Stopped";
        case GattServiceProviderAdvertisementStatus::Started: return "Started";
        case GattServiceProviderAdvertisementStatus::Aborted: return "Aborted";
        case GattServiceProviderAdvertisementStatus::StartedWithoutAllAdvertisementData:
            return "StartedWithoutAllAdvertisementData";
        default: return "Unknown";
    }
}

const char* RadioStateName(RadioState state) {
    switch (state) {
        case RadioState::Unknown: return "Unknown";
        case RadioState::On: return "On";
        case RadioState::Off: return "Off";
        case RadioState::Disabled: return "Disabled";
        default: return "Other";
    }
}

std::string FormatHResult(const winrt::hresult_error& ex) {
    std::ostringstream oss;
    oss << "0x" << std::hex << static_cast<uint32_t>(ex.code().value) << " ("
        << WideToUtf8(std::wstring_view(ex.message())) << ")";
    return oss.str();
}

}  // namespace

struct BleGattServer::Impl {
    BluetoothAdapter adapter{nullptr};
    Radio radio{nullptr};
    event_token radioStateToken{};
    bool hasRadioToken = false;

    GattServiceProvider provider{nullptr};
    GattLocalCharacteristic textChar{nullptr};
    GattServiceProviderAdvertisingParameters advParams{nullptr};

    event_token readToken{};
    event_token writeToken{};
    event_token subscribedToken{};
    event_token advStatusToken{};
    bool hasCharTokens = false;
    bool hasAdvToken = false;

    // 真实物理链路与会话状态追踪（解决已配对设备 CCCD 持久化导致断连不触发 SubscribedClientsChanged 的假已连接问题）
    BluetoothLEDevice trackedLeDevice{nullptr};
    GattSession trackedSession{nullptr};
    event_token connStatusToken{};
    event_token sessionStatusToken{};
    event_token maxPduToken{};
    bool hasConnStatusToken = false;
    bool hasSessionStatusToken = false;
    bool hasMaxPduToken = false;

    std::wstring trackedDeviceId;
    std::wstring connectedDeviceName;
    bool isClientConnected = false;
    uint16_t currentMaxPduSize = 23;

    // 反向发送（电脑 -> 手机）独立 msgId 与回执等待状态
    uint16_t nextOutgoingMsgId = 1;
    struct PendingAckState {
        bool active = false;
        uint16_t msgId = 0;
        size_t rawBytes = 0;
        std::wstring preview;
        std::chrono::steady_clock::time_point deadline{};
    } pendingAck;

    Impl() {
        std::random_device rd;
        nextOutgoingMsgId = static_cast<uint16_t>((rd() % 65535) + 1);
    }

    uint16_t AllocateOutgoingMsgId() {
        const uint16_t id = nextOutgoingMsgId;
        nextOutgoingMsgId = static_cast<uint16_t>((static_cast<uint32_t>(id) + 1) & 0xFFFF);
        return id;
    }

    void FailPendingAckIfAny(BleGattServer& owner, SendTextResultKind kind, const std::wstring& detail) {
        if (!pendingAck.active) {
            return;
        }
        SendTextOutcome outcome;
        outcome.kind = kind;
        outcome.rawBytes = pendingAck.rawBytes;
        outcome.preview = pendingAck.preview;
        outcome.detail = detail;
        pendingAck = PendingAckState{};
        owner.EmitSendResult(std::move(outcome));
    }

    void DetachTrackedClient() {
        if (trackedLeDevice && hasConnStatusToken) {
            try { trackedLeDevice.ConnectionStatusChanged(connStatusToken); } catch (...) {}
            hasConnStatusToken = false;
        }
        if (trackedSession && hasSessionStatusToken) {
            try { trackedSession.SessionStatusChanged(sessionStatusToken); } catch (...) {}
            hasSessionStatusToken = false;
        }
        if (trackedSession && hasMaxPduToken) {
            try { trackedSession.MaxPduSizeChanged(maxPduToken); } catch (...) {}
            hasMaxPduToken = false;
        }
        if (trackedSession) {
            try { trackedSession.Close(); } catch (...) {}
            trackedSession = nullptr;
        }
        if (trackedLeDevice) {
            try { trackedLeDevice.Close(); } catch (...) {}
            trackedLeDevice = nullptr;
        }
        trackedDeviceId.clear();
        connectedDeviceName.clear();
        isClientConnected = false;
        currentMaxPduSize = 23;
        ResetReassembler();
    }

    void ResetReassembler() {
        std::lock_guard<std::mutex> lock(reassemblerMutex);
        reassembler.Reset();
    }

    std::mutex reassemblerMutex;
    FrameReassembler reassembler;

    bool InterruptibleSleep(BleGattServer& owner, int totalMs, bool wakeOnAnyCommand = false) {
        std::unique_lock<std::mutex> lock(owner.queueMutex_);
        owner.queueCv_.wait_for(
            lock,
            std::chrono::milliseconds(totalMs),
            [&] {
                if (owner.stopping_.load()) {
                    return true;
                }
                return wakeOnAnyCommand && !owner.queue_.empty();
            });
        if (owner.stopping_.load()) {
            return false;
        }
        return !(wakeOnAnyCommand && !owner.queue_.empty());
    }

    void RevokeAndClearProvider(RollingLogger& logger) {
        if (textChar && hasCharTokens) {
            try { textChar.ReadRequested(readToken); } catch (...) {}
            try { textChar.WriteRequested(writeToken); } catch (...) {}
            try { textChar.SubscribedClientsChanged(subscribedToken); } catch (...) {}
            hasCharTokens = false;
        }
        if (provider && hasAdvToken) {
            try { provider.AdvertisementStatusChanged(advStatusToken); } catch (...) {}
            hasAdvToken = false;
        }
        if (provider) {
            try {
                const auto st = provider.AdvertisementStatus();
                if (st == GattServiceProviderAdvertisementStatus::Started ||
                    st == GattServiceProviderAdvertisementStatus::StartedWithoutAllAdvertisementData) {
                    provider.StopAdvertising();
                    logger.Info("已停止 BLE 广播");
                }
            } catch (const winrt::hresult_error& ex) {
                logger.Warn("StopAdvertising 异常: " + FormatHResult(ex));
            } catch (...) {
            }
        }
        textChar = nullptr;
        provider = nullptr;
        advParams = nullptr;
        DetachTrackedClient();
    }

    void RevokeAndClearRadio() {
        if (radio && hasRadioToken) {
            try { radio.StateChanged(radioStateToken); } catch (...) {}
            hasRadioToken = false;
        }
        radio = nullptr;
        adapter = nullptr;
    }

    bool EnsureRadioAttached(BleGattServer& owner) {
        if (radio) {
            return true;
        }
        try {
            adapter = BluetoothAdapter::GetDefaultAsync().get();
            if (adapter) {
                radio = adapter.GetRadioAsync().get();
            }
        } catch (const winrt::hresult_error& ex) {
            owner.logger_.Warn("GetDefaultAsync/GetRadioAsync 异常: " + FormatHResult(ex));
        } catch (...) {
        }

        if (!radio) {
            try {
                auto radios = Radio::GetRadiosAsync().get();
                for (uint32_t i = 0; i < radios.Size(); ++i) {
                    auto r = radios.GetAt(i);
                    if (r.Kind() == RadioKind::Bluetooth) {
                        radio = r;
                        break;
                    }
                }
            } catch (const winrt::hresult_error& ex) {
                owner.logger_.Warn("Radio::GetRadiosAsync 异常: " + FormatHResult(ex));
            } catch (...) {
            }
        }

        if (!radio) {
            return false;
        }

        if (!hasRadioToken) {
            radioStateToken = radio.StateChanged([&owner](Radio const& sender, winrt::Windows::Foundation::IInspectable const&) {
                if (owner.stopping_.load() || owner.suppressRadioEvents_.load()) {
                    return;
                }
                try {
                    const auto st = sender.State();
                    owner.logger_.Info(std::string("[蓝牙状态变更] RadioState=") + RadioStateName(st));
                    if (st == RadioState::On) {
                        owner.EnqueueCommand(Command{CommandType::RadioTurnedOn, "蓝牙开关开启"});
                    } else {
                        owner.EnqueueCommand(Command{CommandType::RadioTurnedOff, "蓝牙开关关闭"});
                    }
                } catch (...) {
                }
            });
            hasRadioToken = true;
        }
        return true;
    }

    void BuildAndStartGattService(BleGattServer& owner, const std::string& reason) {
        if (owner.stopping_.load()) {
            return;
        }

        RevokeAndClearProvider(owner.logger_);

        if (!EnsureRadioAttached(owner)) {
            owner.logger_.Warn("[GATT 服务] 未检测到蓝牙适配器或 Radio 对象，保持常驻等待设备就绪");
            owner.EmitStatus(BleStatusKind::NoAdapter, L"未检测到蓝牙适配器");
            return;
        }

        RadioState rState = RadioState::Unknown;
        try {
            rState = radio.State();
        } catch (...) {
        }
        if (rState != RadioState::On) {
            owner.logger_.Info(std::string("[GATT 服务] 当前电脑蓝牙未开启 (") + RadioStateName(rState) + ")，等待用户开启蓝牙");
            owner.EmitStatus(BleStatusKind::BluetoothOff, L"蓝牙未开启");
            return;
        }

        owner.logger_.Info("[GATT 服务] 开始创建并启动服务（触发原因: " + reason + "）");
        owner.EmitStatus(BleStatusKind::Rebuilding, L"正在启动 BLE 服务...");

        if (!adapter) {
            try {
                adapter = BluetoothAdapter::GetDefaultAsync().get();
            } catch (...) {
            }
        }
        if (adapter && !adapter.IsPeripheralRoleSupported()) {
            owner.logger_.Error("[GATT 服务] 当前蓝牙适配器不支持 BLE Peripheral 角色");
            owner.EmitStatus(BleStatusKind::Error, L"蓝牙适配器不支持 BLE 外设模式");
            return;
        }

        try {
            auto svcResult = GattServiceProvider::CreateAsync(kServiceUuid).get();
            if (svcResult.Error() != BluetoothError::Success) {
                const std::string errName = BluetoothErrorName(svcResult.Error());
                owner.logger_.Error("[GATT 服务] 创建 GattServiceProvider 失败: " + errName);
                owner.EmitStatus(BleStatusKind::Error, L"创建 GATT 服务失败 (" + Utf8ToWide(errName) + L")");
                return;
            }
            provider = svcResult.ServiceProvider();

            GattLocalCharacteristicParameters params;
            params.CharacteristicProperties(
                GattCharacteristicProperties::Read |
                GattCharacteristicProperties::Write |
                GattCharacteristicProperties::WriteWithoutResponse |
                GattCharacteristicProperties::Notify);
            params.ReadProtectionLevel(GattProtectionLevel::EncryptionRequired);
            params.WriteProtectionLevel(GattProtectionLevel::EncryptionRequired);
            params.UserDescription(L"Seamless Clipboard Text Channel");

            auto charResult = provider.Service().CreateCharacteristicAsync(kCharUuid, params).get();
            if (charResult.Error() != BluetoothError::Success) {
                const std::string errName = BluetoothErrorName(charResult.Error());
                owner.logger_.Error("[GATT 服务] 创建专用特征 (9f6a4c11-...) 失败: " + errName);
                RevokeAndClearProvider(owner.logger_);
                owner.EmitStatus(BleStatusKind::Error, L"创建 GATT 特征失败 (" + Utf8ToWide(errName) + L")");
                return;
            }
            textChar = charResult.Characteristic();

            // 读请求回调（供调试探测）
            readToken = textChar.ReadRequested([&owner](GattLocalCharacteristic const&, GattReadRequestedEventArgs const& args) {
                auto deferral = args.GetDeferral();
                try {
                    auto req = args.GetRequestAsync().get();
                    const std::string reply = "Seamless Windows M6 GATT Server";
                    req.RespondWithValue(BytesToBuffer(
                        reinterpret_cast<const uint8_t*>(reply.data()), reply.size()));
                    owner.logger_.Info("[READ] 已响应手机读取请求");
                } catch (const winrt::hresult_error& ex) {
                    owner.logger_.Warn("[READ] 处理异常: " + FormatHResult(ex));
                } catch (...) {
                }
                try { deferral.Complete(); } catch (...) {}
            });

            // 写请求回调（手机 -> 电脑 剪贴板文本）
            writeToken = textChar.WriteRequested([this, &owner](GattLocalCharacteristic const&, GattWriteRequestedEventArgs const& args) {
                auto deferral = args.GetDeferral();
                try {
                    auto session = args.Session();
                    if (session) {
                        Command syncCmd;
                        syncCmd.type = CommandType::ResolveConnectedClient;
                        syncCmd.reason = "收到客户端写入";
                        syncCmd.deviceId = std::wstring(session.DeviceId().Id());
                        syncCmd.maxPduSize = session.MaxPduSize();
                        owner.EnqueueCommand(std::move(syncCmd));
                    }
                    auto req = args.GetRequestAsync().get();
                    const auto raw = BufferToBytes(req.Value());

                    // 优先识别单帧应用层回执（msgType = 0x02），绕过文本重组缓冲区，避免干扰双向并发
                    FrameHeader quickHeader;
                    if (ParseFrameHeader(raw, quickHeader) &&
                        quickHeader.msgType == kMsgTypeClipboardAck &&
                        quickHeader.chunkIndex == 0 &&
                        quickHeader.totalChunks == 1) {
                        std::vector<uint8_t> ackBytes(
                            raw.begin() + static_cast<std::ptrdiff_t>(kFrameHeaderSize), raw.end());
                        AckPayload ack{};
                        bool ackValid = ParseAckPayload(ackBytes, ack);
                        if (ackValid) {
                            Command ackCmd;
                            ackCmd.type = CommandType::AckReceived;
                            ackCmd.ackedMsgId = ack.ackedMsgId;
                            ackCmd.ackResultCode = ack.resultCode;
                            owner.EnqueueCommand(std::move(ackCmd));
                        } else {
                            owner.logger_.Warn(
                                "[反向回执] 收到长度异常的 ACK 帧 (rawLen=" + std::to_string(raw.size()) + ")");
                        }
                        if (req.Option() == GattWriteOption::WriteWithResponse) {
                            if (ackValid) {
                                req.Respond();
                            } else {
                                req.RespondWithProtocolError(GattProtocolError::UnlikelyError());
                            }
                        }
                        try { deferral.Complete(); } catch (...) {}
                        return;
                    }

                    FeedResult feedRes;
                    {
                        std::lock_guard<std::mutex> lock(reassemblerMutex);
                        feedRes = reassembler.FeedFrame(raw, GetTickCount64());
                    }

                    bool writeOk = false;
                    switch (feedRes.status) {
                        case FeedStatus::Completed:
                            if (feedRes.totalChunks > 1) {
                                owner.logger_.Info(
                                    "[分片重组] 收齐完整消息 msgId=" + std::to_string(feedRes.msgId) +
                                    " (" + std::to_string(feedRes.totalChunks) + " 帧, " +
                                    std::to_string(feedRes.payload.size()) + " B)");
                            }
                            if (feedRes.msgType == kMsgTypeClipboardText) {
                                if (owner.callbacks_.onTextWritten) {
                                    writeOk = owner.callbacks_.onTextWritten(feedRes.payload);
                                }
                            } else if (feedRes.msgType >= 0x10 && feedRes.msgType <= 0x1F) {
                                if (owner.callbacks_.onControlMessageReceived) {
                                    owner.callbacks_.onControlMessageReceived(feedRes.msgType, feedRes.payload);
                                }
                                writeOk = true;
                            } else {
                                owner.logger_.Warn(
                                    "[分片重组] 忽略未知消息类型 msgType=" + std::to_string(feedRes.msgType));
                                writeOk = true;
                            }
                            break;
                        case FeedStatus::InProgress:
                            if (feedRes.chunkIndex == 0) {
                                owner.logger_.Info(
                                    "[分片重组] 开始接收分片消息 msgId=" + std::to_string(feedRes.msgId) +
                                    " (共 " + std::to_string(feedRes.totalChunks) + " 帧)");
                            }
                            writeOk = true;
                            break;
                        case FeedStatus::DroppedInvalid:
                            owner.logger_.Warn(
                                "[分片重组] 丢弃非法帧 (rawLen=" + std::to_string(raw.size()) + ")");
                            writeOk = false;
                            break;
                        case FeedStatus::DroppedMismatch:
                            owner.logger_.Warn(
                                "[分片重组] 丢弃乱序或不匹配帧 msgId=" + std::to_string(feedRes.msgId) +
                                " chunk=" + std::to_string(feedRes.chunkIndex) +
                                "/" + std::to_string(feedRes.totalChunks));
                            writeOk = false;
                            break;
                        case FeedStatus::DroppedOverflow:
                            owner.logger_.Warn(
                                "[分片重组] 消息超过 16 KB 上限，已清空半包并拒绝写入");
                            writeOk = false;
                            break;
                    }
                    if (req.Option() == GattWriteOption::WriteWithResponse) {
                        if (writeOk) {
                            req.Respond();
                        } else {
                            req.RespondWithProtocolError(GattProtocolError::UnlikelyError());
                        }
                    }
                } catch (const winrt::hresult_error& ex) {
                    owner.logger_.Error("[WRITE] 处理异常: " + FormatHResult(ex));
                } catch (...) {
                    owner.logger_.Error("[WRITE] 处理发生未知异常");
                }
                try { deferral.Complete(); } catch (...) {}
            });

            // 订阅客户端变化回调（识别手机建连 / 断开并解析设备名）
            subscribedToken = textChar.SubscribedClientsChanged([&owner](GattLocalCharacteristic const& sender, winrt::Windows::Foundation::IInspectable const&) {
                if (owner.stopping_.load()) {
                    return;
                }
                try {
                    auto clients = sender.SubscribedClients();
                    const uint32_t count = clients.Size();
                    owner.logger_.Info("[订阅变化] 当前订阅专用特征 Notify 的客户端数: " + std::to_string(count));
                    if (count > 0) {
                        auto session = clients.GetAt(0).Session();
                        Command cmd;
                        cmd.type = CommandType::ResolveConnectedClient;
                        cmd.deviceId = std::wstring(session.DeviceId().Id());
                        cmd.maxPduSize = session.MaxPduSize();
                        owner.EnqueueCommand(std::move(cmd));
                    } else {
                        Command cmd;
                        cmd.type = CommandType::ResolveConnectedClient;
                        cmd.deviceId.clear();
                        cmd.maxPduSize = 23;
                        owner.EnqueueCommand(std::move(cmd));
                    }
                } catch (const winrt::hresult_error& ex) {
                    owner.logger_.Warn("[订阅变化] 读取客户端信息异常: " + FormatHResult(ex));
                } catch (...) {
                }
            });
            hasCharTokens = true;

            // 广播状态变化回调（意外停止时尝试重开广播，绝不触碰蓝牙总开关）
            advStatusToken = provider.AdvertisementStatusChanged(
                [&owner](GattServiceProvider const&, GattServiceProviderAdvertisementStatusChangedEventArgs const& args) {
                    if (owner.stopping_.load()) {
                        return;
                    }
                    const auto st = args.Status();
                    const auto err = args.Error();
                    owner.logger_.Info(
                        std::string("[广播状态变化] Status=") + AdvStatusName(st) +
                        " | Error=" + BluetoothErrorName(err));
                    if (st == GattServiceProviderAdvertisementStatus::Started ||
                        st == GattServiceProviderAdvertisementStatus::StartedWithoutAllAdvertisementData) {
                        owner.EnqueueCommand(Command{
                            CommandType::AdvertisementStarted,
                            std::string("广播状态变为 ") + AdvStatusName(st)});
                    } else if (st == GattServiceProviderAdvertisementStatus::Stopped ||
                               st == GattServiceProviderAdvertisementStatus::Aborted) {
                        owner.EnqueueCommand(Command{
                            CommandType::EnsureAdvertising,
                            std::string("广播状态变为 ") + AdvStatusName(st)});
                    }
                });
            hasAdvToken = true;

            advParams = GattServiceProviderAdvertisingParameters();
            advParams.IsConnectable(true);
            advParams.IsDiscoverable(true);
            provider.StartAdvertising(advParams);

            // 等待 WinRT 广播内部瞬态切换（实测启动后约 10~20ms 由 Aborted/Created 稳定为 Started）
            if (!InterruptibleSleep(owner, 150) || !provider) {
                return;
            }
            const auto advStatus = provider.AdvertisementStatus();
            owner.logger_.Info(
                std::string("[GATT 服务] 专用 128-bit 服务/特征已就绪，广播状态=") + AdvStatusName(advStatus));
            if (advStatus == GattServiceProviderAdvertisementStatus::Started ||
                advStatus == GattServiceProviderAdvertisementStatus::StartedWithoutAllAdvertisementData) {
                if (!isClientConnected) {
                    owner.EmitStatus(BleStatusKind::Advertising, L"等待连接（广播中）");
                }
            } else {
                owner.EmitStatus(
                    BleStatusKind::Error,
                    L"广播未启动 (" + Utf8ToWide(AdvStatusName(advStatus)) + L")");
            }
        } catch (const winrt::hresult_error& ex) {
            owner.logger_.Error("[GATT 服务] 创建或开启广播异常: " + FormatHResult(ex));
            RevokeAndClearProvider(owner.logger_);
            owner.EmitStatus(BleStatusKind::Error, L"BLE 服务启动异常，可右键重试");
        } catch (...) {
            owner.logger_.Error("[GATT 服务] 创建或开启广播发生未知异常");
            RevokeAndClearProvider(owner.logger_);
            owner.EmitStatus(BleStatusKind::Error, L"BLE 服务启动异常，可右键重试");
        }
    }

    void RunRebuildWithGuard(BleGattServer& owner, const std::string& reason) {
        if (!owner.recoveryGuard_.TryBeginRebuild()) {
            owner.logger_.Info("[服务重建] 已有重建在途，合并挂起请求: " + reason);
            return;
        }
        std::string currentReason = reason;
        for (;;) {
            BuildAndStartGattService(owner, currentReason);
            const bool needFollowUp = owner.recoveryGuard_.FinishRebuild();
            if (!needFollowUp || owner.stopping_.load()) {
                break;
            }
            if (!owner.recoveryGuard_.TryBeginRebuild()) {
                break;
            }
            currentReason = "合并挂起重建";
            owner.logger_.Info("[服务重建] 检测到在途期间新增重建请求，串行补跑一轮");
        }
    }

    void EnsureAdvertisingOnWorker(BleGattServer& owner, const std::string& reason, bool forceRestart = false) {
        if (owner.stopping_.load() || !provider || !advParams) {
            return;
        }
        // 断连强制重播不可被同期的 SessionStatusChanged 命令打断（仅响应停止退出）
        const int settleDelayMs = forceRestart ? 150 : 800;
        if (!InterruptibleSleep(owner, settleDelayMs, /*wakeOnAnyCommand=*/!forceRestart)) {
            return;
        }
        if (owner.stopping_.load() || !provider || !advParams) {
            return;
        }
        if (radio) {
            try {
                if (radio.State() != RadioState::On) {
                    return;
                }
            } catch (...) {
                return;
            }
        }
        try {
            const auto st = provider.AdvertisementStatus();
            if (st == GattServiceProviderAdvertisementStatus::Started ||
                st == GattServiceProviderAdvertisementStatus::StartedWithoutAllAdvertisementData) {
                if (!forceRestart) {
                    return;
                }
                owner.logger_.Info(
                    "[广播恢复] 触发源=" + reason + "，WinRT 状态仍为 " + AdvStatusName(st) +
                    "，执行停播再重开以刷新硬件射频广播...");
                try {
                    provider.StopAdvertising();
                } catch (const winrt::hresult_error& ex) {
                    owner.logger_.Warn("[广播恢复] StopAdvertising 异常: " + FormatHResult(ex));
                } catch (...) {
                }
                if (!InterruptibleSleep(owner, 120) || !provider) {
                    return;
                }
            } else {
                owner.logger_.Info("[广播恢复] 触发源=" + reason + "，当前状态=" + AdvStatusName(st) + "，尝试重新开启广播...");
            }
            provider.StartAdvertising(advParams);
            if (!InterruptibleSleep(owner, 150) || !provider) {
                return;
            }
            const auto newSt = provider.AdvertisementStatus();
            owner.logger_.Info(std::string("[广播恢复] 重开结果=") + AdvStatusName(newSt));
            if (!isClientConnected &&
                (newSt == GattServiceProviderAdvertisementStatus::Started ||
                 newSt == GattServiceProviderAdvertisementStatus::StartedWithoutAllAdvertisementData)) {
                owner.EmitStatus(BleStatusKind::Advertising, L"等待连接（广播中）");
            }
        } catch (const winrt::hresult_error& ex) {
            owner.logger_.Warn("[广播恢复] 重开广播异常: " + FormatHResult(ex));
        } catch (...) {
        }
    }

    void ResolveClientOnWorker(BleGattServer& owner, const std::wstring& deviceId, uint16_t maxPduSize) {
        if (deviceId.empty()) {
            const std::wstring prevName = connectedDeviceName;
            const bool wasConnected = isClientConnected;
            DetachTrackedClient();
            if (wasConnected && !prevName.empty()) {
                owner.logger_.Info("[连接断开] 设备已取消订阅/断开: " + WideToUtf8(prevName));
            }
            if (provider) {
                EnsureAdvertisingOnWorker(owner, "客户端取消订阅", /*forceRestart=*/true);
                owner.EmitStatus(BleStatusKind::Advertising, L"等待连接（广播中）");
            }
            return;
        }

        // 若已经追踪同一设备且已经处于连接态，跳过重复绑定，只保留现有监听
        if (trackedDeviceId == deviceId && trackedLeDevice && isClientConnected) {
            return;
        }

        const bool isNewDevice = (trackedDeviceId != deviceId) || !trackedLeDevice;
        std::wstring friendlyName = connectedDeviceName.empty() ? L"已连接手机" : connectedDeviceName;
        bool liveConnected = false;
        uint16_t effectiveMtu = maxPduSize;

        if (isNewDevice) {
            DetachTrackedClient();
            trackedDeviceId = deviceId;
            try {
                trackedLeDevice = BluetoothLEDevice::FromIdAsync(deviceId).get();
                if (trackedLeDevice) {
                    if (!trackedLeDevice.Name().empty()) {
                        friendlyName = std::wstring(trackedLeDevice.Name());
                    }
                    if (trackedLeDevice.ConnectionStatus() == BluetoothConnectionStatus::Connected) {
                        liveConnected = true;
                    }
                    const std::wstring capturedId = deviceId;
                    connStatusToken = trackedLeDevice.ConnectionStatusChanged(
                        [&owner, capturedId](BluetoothLEDevice const& sender, winrt::Windows::Foundation::IInspectable const&) {
                            if (owner.stopping_.load()) {
                                return;
                            }
                            try {
                                const bool connected = (sender.ConnectionStatus() == BluetoothConnectionStatus::Connected);
                                Command cmd;
                                cmd.type = CommandType::LinkStateChanged;
                                cmd.reason = "ConnectionStatusChanged";
                                cmd.deviceId = capturedId;
                                cmd.linkConnected = connected;
                                owner.EnqueueCommand(std::move(cmd));
                            } catch (...) {
                            }
                        });
                    hasConnStatusToken = true;

                    try {
                        trackedSession = GattSession::FromDeviceIdAsync(trackedLeDevice.BluetoothDeviceId()).get();
                        if (trackedSession) {
                            if (trackedSession.SessionStatus() == GattSessionStatus::Active) {
                                liveConnected = true;
                            }
                            if (trackedSession.MaxPduSize() > effectiveMtu) {
                                effectiveMtu = trackedSession.MaxPduSize();
                            }
                            sessionStatusToken = trackedSession.SessionStatusChanged(
                                [&owner, capturedId](GattSession const& sender, GattSessionStatusChangedEventArgs const& args) {
                                    if (owner.stopping_.load()) {
                                        return;
                                    }
                                    try {
                                        const bool active = (args.Status() == GattSessionStatus::Active);
                                        Command cmd;
                                        cmd.type = CommandType::LinkStateChanged;
                                        cmd.reason = "SessionStatusChanged";
                                        cmd.deviceId = capturedId;
                                        cmd.linkConnected = active;
                                        cmd.maxPduSize = sender.MaxPduSize();
                                        owner.EnqueueCommand(std::move(cmd));
                                    } catch (...) {
                                    }
                                });
                            hasSessionStatusToken = true;

                            maxPduToken = trackedSession.MaxPduSizeChanged(
                                [&owner, capturedId](GattSession const& sender, winrt::Windows::Foundation::IInspectable const&) {
                                    if (owner.stopping_.load()) {
                                        return;
                                    }
                                    try {
                                        Command cmd;
                                        cmd.type = CommandType::MaxPduChanged;
                                        cmd.deviceId = capturedId;
                                        cmd.maxPduSize = sender.MaxPduSize();
                                        owner.EnqueueCommand(std::move(cmd));
                                    } catch (...) {
                                    }
                                });
                            hasMaxPduToken = true;
                        }
                    } catch (const winrt::hresult_error& ex) {
                        owner.logger_.Warn("[GattSession 绑定] 异常: " + FormatHResult(ex));
                    } catch (...) {
                    }
                }
            } catch (const winrt::hresult_error& ex) {
                owner.logger_.Warn("[客户端名称解析] 异常: " + FormatHResult(ex));
            } catch (...) {
            }
        } else {
            try {
                if (trackedLeDevice && trackedLeDevice.ConnectionStatus() == BluetoothConnectionStatus::Connected) {
                    liveConnected = true;
                }
                if (trackedSession && trackedSession.SessionStatus() == GattSessionStatus::Active) {
                    liveConnected = true;
                    if (trackedSession.MaxPduSize() > effectiveMtu) {
                        effectiveMtu = trackedSession.MaxPduSize();
                    }
                }
            } catch (...) {
            }
        }

        connectedDeviceName = friendlyName;
        if (effectiveMtu >= 23) {
            currentMaxPduSize = effectiveMtu;
        }
        if (liveConnected) {
            isClientConnected = true;
            owner.logger_.Info(
                "[已连接] 设备=" + WideToUtf8(friendlyName) +
                " | MTU(MaxPduSize)=" + std::to_string(currentMaxPduSize) + " B");
            owner.EmitStatus(BleStatusKind::Connected, L"已连接：" + friendlyName);
        } else {
            isClientConnected = false;
            owner.logger_.Info(
                "[订阅同步] 保留已配对设备订阅记录，但当前物理链路未连接: " + WideToUtf8(friendlyName));
            if (provider) {
                owner.EmitStatus(BleStatusKind::Advertising, L"等待连接（广播中）");
            }
        }
    }

    void HandleLinkStateChangedOnWorker(
        BleGattServer& owner,
        const std::wstring& deviceId,
        bool connected,
        uint16_t maxPduSize,
        const std::string& source) {
        if (deviceId.empty() || deviceId != trackedDeviceId) {
            return;
        }
        const std::wstring displayName = connectedDeviceName.empty() ? L"已连接手机" : connectedDeviceName;

        if (connected) {
            if (isClientConnected) {
                return;
            }
            uint16_t effectiveMtu = maxPduSize;
            if (trackedSession) {
                try {
                    if (trackedSession.MaxPduSize() > effectiveMtu) {
                        effectiveMtu = trackedSession.MaxPduSize();
                    }
                } catch (...) {
                }
            }
            if (effectiveMtu >= 23) {
                currentMaxPduSize = effectiveMtu;
            }
            isClientConnected = true;
            owner.logger_.Info(
                "[已连接] 链路恢复 (" + source + ") 设备=" + WideToUtf8(displayName) +
                " | MTU(MaxPduSize)=" + std::to_string(currentMaxPduSize) + " B");
            owner.EmitStatus(BleStatusKind::Connected, L"已连接：" + displayName);
            return;
        }

        if (!isClientConnected) {
            ResetReassembler();
            FailPendingAckIfAny(owner, SendTextResultKind::Disconnected, L"等待手机确认期间蓝牙已断开");
            return;
        }
        isClientConnected = false;
        ResetReassembler();
        FailPendingAckIfAny(owner, SendTextResultKind::Disconnected, L"等待手机确认期间蓝牙已断开");
        owner.logger_.Info(
            "[连接断开] 物理链路已断开 (" + source + "): " + WideToUtf8(displayName));
        if (provider) {
            owner.EmitStatus(BleStatusKind::Advertising, L"等待连接（广播中）");
            EnsureAdvertisingOnWorker(owner, "链路断开(" + source + ")", /*forceRestart=*/true);
        }
    }

    void HandleMaxPduChangedOnWorker(BleGattServer& owner, const std::wstring& deviceId, uint16_t maxPduSize) {
        if (deviceId.empty() || deviceId != trackedDeviceId || maxPduSize < 23) {
            return;
        }
        if (currentMaxPduSize != maxPduSize) {
            currentMaxPduSize = maxPduSize;
            owner.logger_.Info(
                "[MTU 更新] 当前会话 MaxPduSize=" + std::to_string(currentMaxPduSize) + " B");
        }
    }

    void HandleSendTextOnWorker(
        BleGattServer& owner,
        const std::vector<uint8_t>& rawUtf8,
        const std::wstring& preview) {
        if (rawUtf8.empty()) {
            owner.EmitSendResult(SendTextOutcome{
                SendTextResultKind::Empty, 0, preview, L"当前剪贴板为空"});
            return;
        }
        if (rawUtf8.size() > kMaxMessageBytes) {
            owner.EmitSendResult(SendTextOutcome{
                SendTextResultKind::PayloadTooLarge, rawUtf8.size(), preview, L"文本超过 16 KB 上限，暂不支持蓝牙投送"});
            return;
        }
        if (pendingAck.active) {
            owner.EmitSendResult(SendTextOutcome{
                SendTextResultKind::Busy, rawUtf8.size(), preview, L"上一条剪贴板正在等待手机确认，请稍后重试"});
            return;
        }
        if (!textChar || !isClientConnected) {
            owner.EmitSendResult(SendTextOutcome{
                SendTextResultKind::NotConnected, rawUtf8.size(), preview, L"当前未连接手机，无法投送剪贴板"});
            return;
        }

        GattSubscribedClient targetClient{nullptr};
        uint16_t sessionMtu = currentMaxPduSize;
        try {
            auto clients = textChar.SubscribedClients();
            for (uint32_t i = 0; i < clients.Size(); ++i) {
                auto c = clients.GetAt(i);
                auto sess = c.Session();
                if (sess && std::wstring(sess.DeviceId().Id()) == trackedDeviceId) {
                    targetClient = c;
                    if (sess.MaxPduSize() >= 23) {
                        sessionMtu = std::max(sessionMtu, sess.MaxPduSize());
                    }
                    break;
                }
            }
            if (!targetClient && clients.Size() > 0) {
                targetClient = clients.GetAt(0);
                auto sess = targetClient.Session();
                if (sess && sess.MaxPduSize() >= 23) {
                    sessionMtu = std::max(sessionMtu, sess.MaxPduSize());
                }
            }
        } catch (const winrt::hresult_error& ex) {
            owner.logger_.Warn("[电脑 -> 手机] 读取已订阅客户端失败: " + FormatHResult(ex));
        } catch (...) {
        }

        if (!targetClient) {
            owner.EmitSendResult(SendTextOutcome{
                SendTextResultKind::NotConnected, rawUtf8.size(), preview, L"手机尚未订阅 Notify 通道，请检查手机端连接"});
            return;
        }

        if (trackedSession) {
            try {
                if (trackedSession.MaxPduSize() >= 23) {
                    sessionMtu = std::max(sessionMtu, trackedSession.MaxPduSize());
                }
            } catch (...) {
            }
        }
        currentMaxPduSize = sessionMtu;

        const size_t rawMaxFrame = (sessionMtu > 3) ? static_cast<size_t>(sessionMtu - 3) : 20;
        const size_t maxFrameBytes = std::max<size_t>(20, std::min<size_t>(rawMaxFrame, 512));
        const uint16_t msgId = AllocateOutgoingMsgId();
        const auto frames = EncodeMessageFrames(rawUtf8, msgId, maxFrameBytes, kMsgTypeClipboardText);
        if (frames.empty()) {
            owner.EmitSendResult(SendTextOutcome{
                SendTextResultKind::NotifyFailed, rawUtf8.size(), preview, L"剪贴板文本分片编码失败"});
            return;
        }

        owner.logger_.Info(
            "[电脑 -> 手机] 开始投送 msgId=" + std::to_string(msgId) +
            " (" + std::to_string(rawUtf8.size()) + " B, " +
            std::to_string(frames.size()) + " 帧, maxFrame=" + std::to_string(maxFrameBytes) + " B)");

        for (size_t i = 0; i < frames.size(); ++i) {
            if (owner.stopping_.load() || !isClientConnected || !textChar) {
                owner.logger_.Warn("[电脑 -> 手机] 发送中途链路断开或服务停止，中止剩余分片");
                owner.EmitSendResult(SendTextOutcome{
                    SendTextResultKind::Disconnected, rawUtf8.size(), preview, L"发送中途蓝牙连接已断开"});
                return;
            }
            try {
                auto buf = BytesToBuffer(frames[i].data(), frames[i].size());
                auto res = textChar.NotifyValueAsync(buf, targetClient).get();
                if (res.Status() != GattCommunicationStatus::Success) {
                    owner.logger_.Warn(
                        "[电脑 -> 手机] Notify 发送失败 msgId=" + std::to_string(msgId) +
                        " chunk=" + std::to_string(i) + "/" + std::to_string(frames.size()) +
                        " status=" + std::to_string(static_cast<int>(res.Status())));
                    owner.EmitSendResult(SendTextOutcome{
                        SendTextResultKind::NotifyFailed, rawUtf8.size(), preview, L"蓝牙发送失败，请检查手机连接状态"});
                    return;
                }
            } catch (const winrt::hresult_error& ex) {
                owner.logger_.Warn(
                    "[电脑 -> 手机] Notify 异常 msgId=" + std::to_string(msgId) +
                    " chunk=" + std::to_string(i) + ": " + FormatHResult(ex));
                owner.EmitSendResult(SendTextOutcome{
                    SendTextResultKind::NotifyFailed, rawUtf8.size(), preview, L"蓝牙发送异常，请稍后重试"});
                return;
            } catch (...) {
                owner.logger_.Warn("[电脑 -> 手机] Notify 发生未知异常");
                owner.EmitSendResult(SendTextOutcome{
                    SendTextResultKind::NotifyFailed, rawUtf8.size(), preview, L"蓝牙发送发生未知异常"});
                return;
            }
        }

        pendingAck.active = true;
        pendingAck.msgId = msgId;
        pendingAck.rawBytes = rawUtf8.size();
        pendingAck.preview = preview;
        pendingAck.deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(5000);
        owner.logger_.Info(
            "[电脑 -> 手机] 全部 " + std::to_string(frames.size()) +
            " 帧 Notify 已发出，等待手机端写入回执 (msgId=" + std::to_string(msgId) + ")...");
    }

    void HandleSendControlOnWorker(
        BleGattServer& owner,
        uint8_t msgType,
        const std::vector<uint8_t>& payload) {
        if (payload.empty() || payload.size() > kMaxMessageBytes || !textChar || !isClientConnected) {
            owner.logger_.Warn(
                "[BLE 信令] 无法发送控制帧 msgType=" + std::to_string(msgType) +
                "（未连接或载荷非法）");
            return;
        }

        GattSubscribedClient targetClient{nullptr};
        uint16_t sessionMtu = currentMaxPduSize;
        try {
            auto clients = textChar.SubscribedClients();
            for (uint32_t i = 0; i < clients.Size(); ++i) {
                auto c = clients.GetAt(i);
                auto sess = c.Session();
                if (sess && std::wstring(sess.DeviceId().Id()) == trackedDeviceId) {
                    targetClient = c;
                    if (sess.MaxPduSize() >= 23) {
                        sessionMtu = std::max(sessionMtu, sess.MaxPduSize());
                    }
                    break;
                }
            }
            if (!targetClient && clients.Size() > 0) {
                targetClient = clients.GetAt(0);
                auto sess = targetClient.Session();
                if (sess && sess.MaxPduSize() >= 23) {
                    sessionMtu = std::max(sessionMtu, sess.MaxPduSize());
                }
            }
        } catch (...) {
        }
        if (!targetClient) {
            owner.logger_.Warn("[BLE 信令] 未找到已订阅客户端，放弃发送控制帧");
            return;
        }

        const size_t rawMaxFrame = (sessionMtu > 3) ? static_cast<size_t>(sessionMtu - 3) : 20;
        const size_t maxFrameBytes = std::max<size_t>(20, std::min<size_t>(rawMaxFrame, 512));
        const uint16_t msgId = AllocateOutgoingMsgId();
        const auto frames = EncodeMessageFrames(payload, msgId, maxFrameBytes, msgType);
        if (frames.empty()) {
            return;
        }

        for (size_t i = 0; i < frames.size(); ++i) {
            if (owner.stopping_.load() || !isClientConnected || !textChar) {
                return;
            }
            try {
                auto buf = BytesToBuffer(frames[i].data(), frames[i].size());
                auto res = textChar.NotifyValueAsync(buf, targetClient).get();
                if (res.Status() != GattCommunicationStatus::Success) {
                    owner.logger_.Warn(
                        "[BLE 信令] Notify 发送控制帧失败 msgType=" + std::to_string(msgType) +
                        " chunk=" + std::to_string(i));
                    return;
                }
            } catch (const winrt::hresult_error& ex) {
                owner.logger_.Warn("[BLE 信令] Notify 异常: " + FormatHResult(ex));
                return;
            } catch (...) {
                return;
            }
        }
        owner.logger_.Info(
            "[BLE 信令] 已下发控制消息 msgType=0x" +
            ([msgType] {
                std::ostringstream oss;
                oss << std::hex << static_cast<int>(msgType);
                return oss.str();
            })() +
            " (" + std::to_string(payload.size()) + " B, " + std::to_string(frames.size()) + " 帧)");
    }

    void HandleAckReceivedOnWorker(BleGattServer& owner, uint16_t ackedMsgId, uint8_t resultCode) {
        if (!pendingAck.active) {
            owner.logger_.Info(
                "[反向回执] 收到无对应等待任务的 ACK (ackedMsgId=" + std::to_string(ackedMsgId) +
                ", result=" + std::to_string(resultCode) + ")，已忽略");
            return;
        }
        if (pendingAck.msgId != ackedMsgId) {
            owner.logger_.Warn(
                "[反向回执] 收到 msgId 不匹配的 ACK (expect=" + std::to_string(pendingAck.msgId) +
                ", actual=" + std::to_string(ackedMsgId) + ")，已忽略");
            return;
        }

        SendTextOutcome outcome;
        outcome.rawBytes = pendingAck.rawBytes;
        outcome.preview = pendingAck.preview;
        if (resultCode == kAckResultSuccess) {
            outcome.kind = SendTextResultKind::Success;
            owner.logger_.Info(
                "[电脑 -> 手机] 收到手机端写入成功回执 (msgId=" + std::to_string(ackedMsgId) +
                ", " + std::to_string(outcome.rawBytes) + " B)");
        } else {
            outcome.kind = SendTextResultKind::PeerWriteFailed;
            outcome.detail = L"手机端写入系统剪贴板失败，请检查手机剪贴板权限";
            owner.logger_.Warn(
                "[电脑 -> 手机] 收到手机端写入失败回执 (msgId=" + std::to_string(ackedMsgId) +
                ", resultCode=" + std::to_string(resultCode) + ")");
        }
        pendingAck = PendingAckState{};
        owner.EmitSendResult(std::move(outcome));
    }

    void ResetBluetoothRadioOnWorker(BleGattServer& owner) {
        owner.logger_.Info("[手动重置蓝牙] 开始执行：关闭蓝牙 2 秒 -> 重开 -> 重建 GATT 服务");
        owner.EmitStatus(BleStatusKind::ResettingRadio, L"正在重置电脑蓝牙...");

        RevokeAndClearProvider(owner.logger_);

        if (!EnsureRadioAttached(owner)) {
            owner.logger_.Error("[手动重置蓝牙] 未检测到电脑蓝牙 Radio，无法重置");
            owner.EmitStatus(BleStatusKind::NoAdapter, L"未检测到蓝牙适配器");
            return;
        }

        owner.suppressRadioEvents_.store(true);
        struct ResetGuard {
            std::atomic<bool>& flag;
            ~ResetGuard() { flag.store(false); }
        } guard{owner.suppressRadioEvents_};

        try {
            const auto offStatus = radio.SetStateAsync(RadioState::Off).get();
            owner.logger_.Info("[手动重置蓝牙] SetStateAsync(Off) 返回=" + std::to_string(static_cast<int>(offStatus)));
            if (!InterruptibleSleep(owner, 2000)) {
                return;
            }
            const auto onStatus = radio.SetStateAsync(RadioState::On).get();
            owner.logger_.Info("[手动重置蓝牙] SetStateAsync(On) 返回=" + std::to_string(static_cast<int>(onStatus)));
            if (!InterruptibleSleep(owner, 1000)) {
                return;
            }
            // 重新获取 adapter 引用，避免驱动重建后持有旧对象
            adapter = nullptr;
        } catch (const winrt::hresult_error& ex) {
            owner.logger_.Error("[手动重置蓝牙] Radio 控制异常: " + FormatHResult(ex));
            owner.EmitStatus(BleStatusKind::Error, L"重置电脑蓝牙失败");
            return;
        } catch (...) {
            owner.logger_.Error("[手动重置蓝牙] Radio 控制发生未知异常");
            owner.EmitStatus(BleStatusKind::Error, L"重置电脑蓝牙失败");
            return;
        }

        guard.flag.store(false);
        RunRebuildWithGuard(owner, "手动重置电脑蓝牙完成");
    }
};

BleGattServer::BleGattServer(RollingLogger& logger, RecoveryGuard& recoveryGuard, BleServerCallbacks callbacks)
    : impl_(std::make_unique<Impl>()),
      logger_(logger),
      recoveryGuard_(recoveryGuard),
      callbacks_(std::move(callbacks)) {}

BleGattServer::~BleGattServer() {
    Stop();
}

void BleGattServer::Start() {
    if (worker_.joinable()) {
        return;
    }
    stopping_.store(false);
    worker_ = std::thread(&BleGattServer::WorkerLoop, this);
    EnqueueCommand(Command{CommandType::StartOrRebuild, "进程启动"});
}

void BleGattServer::Stop() {
    if (!worker_.joinable()) {
        return;
    }
    stopping_.store(true);
    {
        std::lock_guard<std::mutex> lock(queueMutex_);
        queue_.clear();
        queue_.push_back(Command{CommandType::Shutdown, "进程退出"});
    }
    queueCv_.notify_all();
    worker_.join();
}

void BleGattServer::RequestRestartService(const std::string& reason) {
    EnqueueCommand(Command{CommandType::RestartService, reason});
}

void BleGattServer::RequestResetBluetoothRadio() {
    EnqueueCommand(Command{CommandType::ResetBluetoothRadio, "托盘手动重置电脑蓝牙"});
}

void BleGattServer::NotifyDeviceChange() {
    EnqueueCommand(Command{CommandType::DeviceChanged, "系统硬件设备变更"});
}

void BleGattServer::RequestSendText(std::vector<uint8_t> rawUtf8, std::wstring preview) {
    Command cmd;
    cmd.type = CommandType::SendText;
    cmd.payload = std::move(rawUtf8);
    cmd.preview = std::move(preview);
    EnqueueCommand(std::move(cmd));
}

void BleGattServer::RequestSendControlMessage(uint8_t msgType, std::vector<uint8_t> payload) {
    Command cmd;
    cmd.type = CommandType::SendControl;
    cmd.controlMsgType = msgType;
    cmd.payload = std::move(payload);
    EnqueueCommand(std::move(cmd));
}

void BleGattServer::EnqueueCommand(Command cmd) {
    {
        std::lock_guard<std::mutex> lock(queueMutex_);
        if (stopping_.load() && cmd.type != CommandType::Shutdown) {
            return;
        }
        queue_.push_back(std::move(cmd));
    }
    queueCv_.notify_one();
}

void BleGattServer::EmitStatus(BleStatusKind kind, std::wstring text) {
    if (callbacks_.onStatusChanged) {
        callbacks_.onStatusChanged(BleStatusSnapshot{kind, std::move(text)});
    }
}

void BleGattServer::EmitSendResult(SendTextOutcome outcome) {
    if (callbacks_.onSendTextFinished) {
        callbacks_.onSendTextFinished(std::move(outcome));
    }
}

void BleGattServer::WorkerLoop() {
    // 独立 MTA 工作线程：合法执行所有 WinRT 异步操作，且串行化所有状态变更，杜绝竞态。
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    logger_.Info("BLE 工作线程已启动 (MTA)");

    for (;;) {
        Command cmd;
        bool ackTimedOut = false;
        {
            std::unique_lock<std::mutex> lock(queueMutex_);
            if (impl_->pendingAck.active) {
                const bool hasCmd = queueCv_.wait_until(
                    lock, impl_->pendingAck.deadline, [&] { return !queue_.empty(); });
                if (!hasCmd) {
                    ackTimedOut = true;
                }
            } else {
                queueCv_.wait(lock, [&] { return !queue_.empty(); });
            }
            if (!ackTimedOut) {
                cmd = std::move(queue_.front());
                queue_.pop_front();
            }
        }

        if (ackTimedOut) {
            logger_.Warn(
                "[电脑 -> 手机] 等待手机端写入回执超时 (msgId=" +
                std::to_string(impl_->pendingAck.msgId) + ")");
            impl_->FailPendingAckIfAny(
                *this, SendTextResultKind::AckTimeout, L"等待手机端写入确认超时，请检查手机端是否在线");
            continue;
        }

        if (cmd.type == CommandType::Shutdown) {
            break;
        }

        switch (cmd.type) {
            case CommandType::StartOrRebuild:
            case CommandType::RestartService:
                impl_->FailPendingAckIfAny(*this, SendTextResultKind::Disconnected, L"蓝牙服务重建，本次投送已中断");
                impl_->RunRebuildWithGuard(*this, cmd.reason);
                break;

            case CommandType::ResetBluetoothRadio:
                impl_->FailPendingAckIfAny(*this, SendTextResultKind::Disconnected, L"正在重置电脑蓝牙，本次投送已中断");
                impl_->ResetBluetoothRadioOnWorker(*this);
                break;

            case CommandType::RadioTurnedOff:
                impl_->FailPendingAckIfAny(*this, SendTextResultKind::Disconnected, L"电脑蓝牙已关闭，本次投送已中断");
                impl_->RevokeAndClearProvider(logger_);
                EmitStatus(BleStatusKind::BluetoothOff, L"蓝牙未开启");
                break;

            case CommandType::RadioTurnedOn:
                if (impl_->InterruptibleSleep(*this, 500)) {
                    impl_->adapter = nullptr;
                    impl_->RunRebuildWithGuard(*this, "电脑蓝牙重新开启");
                }
                break;

            case CommandType::AdvertisementStarted:
                if (impl_->provider && !impl_->isClientConnected) {
                    EmitStatus(BleStatusKind::Advertising, L"等待连接（广播中）");
                }
                break;

            case CommandType::EnsureAdvertising:
                impl_->EnsureAdvertisingOnWorker(*this, cmd.reason);
                break;

            case CommandType::ResolveConnectedClient:
                impl_->ResolveClientOnWorker(*this, cmd.deviceId, cmd.maxPduSize);
                break;

            case CommandType::LinkStateChanged:
                impl_->HandleLinkStateChangedOnWorker(
                    *this, cmd.deviceId, cmd.linkConnected, cmd.maxPduSize, cmd.reason);
                break;

            case CommandType::MaxPduChanged:
                impl_->HandleMaxPduChangedOnWorker(*this, cmd.deviceId, cmd.maxPduSize);
                break;

            case CommandType::SendText:
                impl_->HandleSendTextOnWorker(*this, cmd.payload, cmd.preview);
                break;

            case CommandType::SendControl:
                impl_->HandleSendControlOnWorker(*this, cmd.controlMsgType, cmd.payload);
                break;

            case CommandType::AckReceived:
                impl_->HandleAckReceivedOnWorker(*this, cmd.ackedMsgId, cmd.ackResultCode);
                break;

            case CommandType::DeviceChanged:
                if (!impl_->provider) {
                    // 若 Radio 句柄仍有效且明确为关闭态，说明只是用户关了蓝牙引发的设备树波动，直接跳过不刷屏
                    bool radioKnownOff = false;
                    if (impl_->radio) {
                        try {
                            radioKnownOff = (impl_->radio.State() != RadioState::On);
                        } catch (...) {
                            radioKnownOff = false;
                        }
                    }
                    if (!radioKnownOff) {
                        impl_->RevokeAndClearRadio();
                        impl_->RunRebuildWithGuard(*this, cmd.reason);
                    }
                }
                break;

            case CommandType::Shutdown:
                break;
        }
    }

    impl_->RevokeAndClearProvider(logger_);
    impl_->RevokeAndClearRadio();
    logger_.Info("BLE 工作线程已安全退出");
    winrt::uninit_apartment();
}

}  // namespace seamless
