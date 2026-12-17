#include "ble_gatt_server.h"
#include "utf8_util.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <winrt/Windows.Devices.Bluetooth.GenericAttributeProfile.h>
#include <winrt/Windows.Devices.Bluetooth.h>
#include <winrt/Windows.Devices.Radios.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Storage.Streams.h>

#include <chrono>
#include <sstream>

namespace seamless {

namespace {

using namespace winrt;
using namespace winrt::Windows::Devices::Bluetooth;
using namespace winrt::Windows::Devices::Bluetooth::GenericAttributeProfile;
using namespace winrt::Windows::Devices::Radios;
using namespace winrt::Windows::Storage::Streams;

// 0000fff0-0000-1000-8000-00805f9b34fb
constexpr guid kServiceUuid{
    0x0000fff0, 0x0000, 0x1000, {0x80, 0x00, 0x00, 0x80, 0x5f, 0x9b, 0x34, 0xfb}};

// 0000fff1-0000-1000-8000-00805f9b34fb
constexpr guid kCharUuid{
    0x0000fff1, 0x0000, 0x1000, {0x80, 0x00, 0x00, 0x80, 0x5f, 0x9b, 0x34, 0xfb}};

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

    std::wstring connectedDeviceName;

    bool InterruptibleSleep(BleGattServer& owner, int totalMs) {
        std::unique_lock<std::mutex> lock(owner.queueMutex_);
        owner.queueCv_.wait_for(
            lock,
            std::chrono::milliseconds(totalMs),
            [&] { return owner.stopping_.load(); });
        return !owner.stopping_.load();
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
        connectedDeviceName.clear();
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
        owner.logger_.Info("[GATT 服务] 开始创建并启动服务（触发原因: " + reason + "）");
        owner.EmitStatus(BleStatusKind::Rebuilding, L"正在启动 BLE 服务...");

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
                owner.logger_.Error("[GATT 服务] 创建特征 0xFFF1 失败: " + errName);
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
            writeToken = textChar.WriteRequested([&owner](GattLocalCharacteristic const&, GattWriteRequestedEventArgs const& args) {
                auto deferral = args.GetDeferral();
                try {
                    auto req = args.GetRequestAsync().get();
                    const auto raw = BufferToBytes(req.Value());
                    bool writeOk = false;
                    if (owner.callbacks_.onTextWritten) {
                        writeOk = owner.callbacks_.onTextWritten(raw);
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
                    owner.logger_.Info("[订阅变化] 当前订阅 0xFFF1 Notify 的客户端数: " + std::to_string(count));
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
                std::string("[GATT 服务] 0xFFF0 / 0xFFF1 已就绪，广播状态=") + AdvStatusName(advStatus));
            if (advStatus == GattServiceProviderAdvertisementStatus::Started ||
                advStatus == GattServiceProviderAdvertisementStatus::StartedWithoutAllAdvertisementData) {
                if (connectedDeviceName.empty()) {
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

    void EnsureAdvertisingOnWorker(BleGattServer& owner, const std::string& reason) {
        if (owner.stopping_.load() || !provider || !advParams) {
            return;
        }
        // 先延迟等待短暂瞬态（如启动时 12ms 内 Aborted -> Started）自然稳定，再二次复查状态
        if (!InterruptibleSleep(owner, 800)) {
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
                return;
            }
            owner.logger_.Info("[广播恢复] 触发源=" + reason + "，当前状态=" + AdvStatusName(st) + "，尝试重新开启广播...");
            provider.StartAdvertising(advParams);
            if (!InterruptibleSleep(owner, 150) || !provider) {
                return;
            }
            const auto newSt = provider.AdvertisementStatus();
            owner.logger_.Info(std::string("[广播恢复] 重开结果=") + AdvStatusName(newSt));
            if (connectedDeviceName.empty() &&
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
            if (!connectedDeviceName.empty()) {
                owner.logger_.Info("[连接断开] 设备已取消订阅/断开: " + WideToUtf8(connectedDeviceName));
                connectedDeviceName.clear();
            }
            if (provider) {
                EnsureAdvertisingOnWorker(owner, "客户端断开");
                owner.EmitStatus(BleStatusKind::Advertising, L"等待连接（广播中）");
            }
            return;
        }

        std::wstring friendlyName = L"已连接手机";
        try {
            auto dev = BluetoothLEDevice::FromIdAsync(deviceId).get();
            if (dev && !dev.Name().empty()) {
                friendlyName = std::wstring(dev.Name());
            }
        } catch (const winrt::hresult_error& ex) {
            owner.logger_.Warn("[客户端名称解析] 异常: " + FormatHResult(ex));
        } catch (...) {
        }

        connectedDeviceName = friendlyName;
        owner.logger_.Info(
            "[已连接] 设备=" + WideToUtf8(friendlyName) +
            " | MTU(MaxPduSize)=" + std::to_string(maxPduSize) + " B");
        owner.EmitStatus(BleStatusKind::Connected, L"已连接：" + friendlyName);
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

void BleGattServer::WorkerLoop() {
    // 独立 MTA 工作线程：合法执行所有 WinRT 异步操作，且串行化所有状态变更，杜绝竞态。
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    logger_.Info("BLE 工作线程已启动 (MTA)");

    for (;;) {
        Command cmd;
        {
            std::unique_lock<std::mutex> lock(queueMutex_);
            queueCv_.wait(lock, [&] { return !queue_.empty(); });
            cmd = std::move(queue_.front());
            queue_.pop_front();
        }

        if (cmd.type == CommandType::Shutdown) {
            break;
        }

        switch (cmd.type) {
            case CommandType::StartOrRebuild:
            case CommandType::RestartService:
                impl_->RunRebuildWithGuard(*this, cmd.reason);
                break;

            case CommandType::ResetBluetoothRadio:
                impl_->ResetBluetoothRadioOnWorker(*this);
                break;

            case CommandType::RadioTurnedOff:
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
                if (impl_->provider && impl_->connectedDeviceName.empty()) {
                    EmitStatus(BleStatusKind::Advertising, L"等待连接（广播中）");
                }
                break;

            case CommandType::EnsureAdvertising:
                impl_->EnsureAdvertisingOnWorker(*this, cmd.reason);
                break;

            case CommandType::ResolveConnectedClient:
                impl_->ResolveClientOnWorker(*this, cmd.deviceId, cmd.maxPduSize);
                break;

            case CommandType::DeviceChanged:
                if (!impl_->provider) {
                    impl_->RevokeAndClearRadio();
                    impl_->RunRebuildWithGuard(*this, cmd.reason);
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
