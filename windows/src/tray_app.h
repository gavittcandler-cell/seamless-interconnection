#pragma once

#include "autostart_manager.h"
#include "ble_gatt_server.h"
#include "clipboard_reader.h"
#include "clipboard_writer.h"
#include "config_store.h"
#include "p2p_server.h"
#include "recovery_guard.h"
#include "rolling_logger.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <shellapi.h>

#include <atomic>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>

namespace seamless {

class TrayApp {
public:
    TrayApp(
        HINSTANCE hInstance,
        RollingLogger& logger,
        ConfigStore& configStore,
        AutostartManager& autostartManager,
        ClipboardWriter& clipboardWriter,
        ClipboardReader& clipboardReader,
        RecoveryGuard& recoveryGuard);
    ~TrayApp();

    TrayApp(const TrayApp&) = delete;
    TrayApp& operator=(const TrayApp&) = delete;

    // 创建隐藏窗口、托盘图标、启动 BLE 服务端并进入消息循环；返回进程退出码。
    int Run();

private:
    static LRESULT CALLBACK WndProcStatic(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam);
    LRESULT HandleMessage(UINT msg, WPARAM wParam, LPARAM lParam);

    void CreateTrayIcons();
    void DestroyTrayIcons();
    HICON IconForStatus(BleStatusKind kind) const;

    bool AddTrayIcon();
    void RemoveTrayIcon();
    void UpdateTrayIconAndTooltip();
    void ShowTrayNotification(
        const std::wstring& title,
        const std::wstring& body,
        DWORD infoFlags = NIIF_INFO | NIIF_NOSOUND);
    void ShowContextMenu();
    void RequestEnvironmentCheckAsync(bool allowBalloon);
    void WaitProcessAndRefreshEnvAsync(HANDLE processHandle);
    void PromptAndOpenPairingSettings();
    void PromptAndOpenBtPowerSettings();
    void OpenHotkeySettingsDialog();
    bool RegisterConfiguredHotkey(uint32_t modifiers, uint32_t vk, uint32_t* outError = nullptr);
    void UnregisterSendHotkey();
    void TriggerSendClipboardToPhone();

    void OnCommand(UINT cmdId);
    void OnPowerBroadcast(WPARAM powerEvent);
    bool HandleClipboardWriteFromBle(const std::vector<uint8_t>& rawUtf8);
    void HandleBleControlMessage(uint8_t msgType, const std::vector<uint8_t>& payload);
    P2pReceiveResult HandleP2pContentReceived(const P2pIncomingContent& content);
    void HandleP2pSendFinished(const P2pSendOutcome& outcome);
    void HandleStatusUpdateFromBle(const BleStatusSnapshot& status);
    void HandleSendTextFinishedFromBle(const SendTextOutcome& outcome);

    HINSTANCE hInstance_ = nullptr;
    HWND hwnd_ = nullptr;
    HPOWERNOTIFY powerNotify_ = nullptr;
    UINT wmTaskbarCreated_ = 0;

    RollingLogger& logger_;
    ConfigStore& configStore_;
    AutostartManager& autostartManager_;
    ClipboardWriter& clipboardWriter_;
    ClipboardReader& clipboardReader_;
    RecoveryGuard& recoveryGuard_;

    AppConfig config_{};
    std::unique_ptr<BleGattServer> bleServer_;
    std::unique_ptr<P2pServer> p2pServer_;

    enum class ActiveBalloonKind {
        None,
        Clipboard,
        PairingNotifyDisabled,
        BluetoothPowerSavingEnabled,
    };

    HICON iconGreen_ = nullptr;
    HICON iconBlue_ = nullptr;
    HICON iconGray_ = nullptr;
    bool trayAdded_ = false;
    bool sendHotkeyRegistered_ = false;
    bool hotkeyDialogOpen_ = false;
    ActiveBalloonKind lastBalloonKind_ = ActiveBalloonKind::None;
    bool pairingNotifyEnabled_ = true;
    bool pairingNotifyPromptShown_ = false;
    bool btPowerSavingPromptShown_ = false;
    std::wstring btPowerSavingInstanceId_;

    std::atomic<bool> envCheckRunning_{false};
    std::thread envCheckThread_;
    std::thread settingsWaitThread_;

    std::mutex statusMutex_;
    BleStatusSnapshot currentStatus_{};
    std::atomic<bool> shuttingDown_{false};
};

}  // namespace seamless
