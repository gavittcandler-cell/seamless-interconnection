#include "tray_app.h"
#include "bt_power_saving_checker.h"
#include "frame_reassembler.h"
#include "hotkey_dialog.h"
#include "hotkey_util.h"
#include "pairing_notify_checker.h"
#include "utf8_util.h"

#include <dbt.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

namespace seamless {

namespace {

constexpr const wchar_t* kWindowClassName = L"SeamlessInterconnectionTrayWindow";
constexpr UINT kTrayIconId = 1;

constexpr UINT WM_APP_TRAY = WM_APP + 1;
constexpr UINT WM_APP_STATUS_UPDATE = WM_APP + 2;
constexpr UINT WM_APP_CLIPBOARD_WRITE = WM_APP + 3;
constexpr UINT WM_APP_ENV_CHECK_DONE = WM_APP + 4;
constexpr UINT WM_APP_REFRESH_ENV_REQUEST = WM_APP + 5;
constexpr UINT WM_APP_SEND_TEXT_DONE = WM_APP + 6;

constexpr int kHotkeySendClipboardId = 1;

constexpr UINT_PTR kTimerWakeDebounce = 1001;
constexpr const wchar_t* kAppVersionText = L"v1.0";

// 托盘右键菜单命令 ID
constexpr UINT IDM_STATUS = 2001;
constexpr UINT IDM_TOGGLE_NOTIFY = 2002;
constexpr UINT IDM_TOGGLE_AUTOSTART = 2003;
constexpr UINT IDM_RESTART_BLE = 2004;
constexpr UINT IDM_RESET_BLUETOOTH = 2005;
constexpr UINT IDM_OPEN_LOG = 2006;
constexpr UINT IDM_EXIT = 2007;
constexpr UINT IDM_OPEN_PAIRING_SETTINGS = 2008;
constexpr UINT IDM_OPEN_BT_POWER_SETTINGS = 2009;
constexpr UINT IDM_INFO = 2010;
constexpr UINT IDM_SET_SEND_HOTKEY = 2011;

struct EnvCheckPayload {
    bool pairingNotifyEnabled = true;
    std::optional<std::wstring> btPowerSavingInstanceId;
    bool allowBalloon = false;
};

std::wstring GetLocalComputerNameText() {
    wchar_t buf[MAX_COMPUTERNAME_LENGTH + 1]{};
    DWORD len = ARRAYSIZE(buf);
    if (GetComputerNameW(buf, &len) && len > 0) {
        return std::wstring(buf, len);
    }
    return L"Windows PC";
}

struct ClipboardDispatchPayload {
    std::wstring text;
    size_t rawBytes = 0;
    bool success = false;
};

// 基于嵌入资源中的 A2 应用图标生成 32x32 托盘图标，并在右下角叠加带白边的状态圆点。
HICON CreateA2StatusIcon(HINSTANCE hInstance, BYTE dotR, BYTE dotG, BYTE dotB) {
    constexpr int kSize = 32;
    HICON baseIcon = static_cast<HICON>(
        LoadImageW(hInstance, MAKEINTRESOURCEW(1), IMAGE_ICON, kSize, kSize, LR_DEFAULTCOLOR));

    BITMAPV5HEADER bi{};
    bi.bV5Size = sizeof(BITMAPV5HEADER);
    bi.bV5Width = kSize;
    bi.bV5Height = -kSize;  // top-down
    bi.bV5Planes = 1;
    bi.bV5BitCount = 32;
    bi.bV5Compression = BI_BITFIELDS;
    bi.bV5RedMask = 0x00FF0000;
    bi.bV5GreenMask = 0x0000FF00;
    bi.bV5BlueMask = 0x000000FF;
    bi.bV5AlphaMask = 0xFF000000;

    void* bits = nullptr;
    HDC screenDc = GetDC(nullptr);
    HBITMAP colorBmp = CreateDIBSection(
        screenDc,
        reinterpret_cast<BITMAPINFO*>(&bi),
        DIB_RGB_COLORS,
        &bits,
        nullptr,
        0);
    if (!colorBmp || !bits) {
        ReleaseDC(nullptr, screenDc);
        if (colorBmp) DeleteObject(colorBmp);
        return baseIcon ? baseIcon : LoadIconW(nullptr, IDI_APPLICATION);
    }

    auto* pixels = static_cast<uint32_t*>(bits);
    std::memset(pixels, 0, kSize * kSize * sizeof(uint32_t));

    if (baseIcon) {
        HDC memDc = CreateCompatibleDC(screenDc);
        HGDIOBJ oldBmp = SelectObject(memDc, colorBmp);
        DrawIconEx(memDc, 0, 0, baseIcon, kSize, kSize, 0, nullptr, DI_NORMAL);
        SelectObject(memDc, oldBmp);
        DeleteDC(memDc);
        DestroyIcon(baseIcon);
    }
    ReleaseDC(nullptr, screenDc);

    // 在右下角叠加抗锯齿状态圆点（外圈 1.5px 白色描边，内圈实心语义色）
    const float cx = 25.0f;
    const float cy = 25.0f;
    const float innerR = 4.5f;
    const float outerR = 6.2f;
    for (int y = 0; y < kSize; ++y) {
        for (int x = 0; x < kSize; ++x) {
            const float dx = static_cast<float>(x) - cx;
            const float dy = static_cast<float>(y) - cy;
            const float dist = std::sqrt(dx * dx + dy * dy);
            if (dist <= outerR + 0.5f) {
                float coverage = 1.0f;
                if (dist > outerR - 0.5f) {
                    coverage = std::clamp(outerR + 0.5f - dist, 0.0f, 1.0f);
                }
                BYTE sr = 255, sg = 255, sb = 255;
                if (dist <= innerR) {
                    sr = dotR;
                    sg = dotG;
                    sb = dotB;
                } else if (dist < innerR + 1.0f) {
                    const float t = dist - innerR;
                    sr = static_cast<BYTE>(dotR * (1.0f - t) + 255.0f * t);
                    sg = static_cast<BYTE>(dotG * (1.0f - t) + 255.0f * t);
                    sb = static_cast<BYTE>(dotB * (1.0f - t) + 255.0f * t);
                }
                const uint32_t dst = pixels[y * kSize + x];
                const float da = static_cast<float>((dst >> 24) & 0xFF) / 255.0f;
                const float dr = static_cast<float>((dst >> 16) & 0xFF);
                const float dg = static_cast<float>((dst >> 8) & 0xFF);
                const float db = static_cast<float>(dst & 0xFF);

                const float outA = coverage + da * (1.0f - coverage);
                if (outA > 0.0f) {
                    const float outR = (sr * coverage + dr * da * (1.0f - coverage)) / outA;
                    const float outG = (sg * coverage + dg * da * (1.0f - coverage)) / outA;
                    const float outB = (sb * coverage + db * da * (1.0f - coverage)) / outA;
                    pixels[y * kSize + x] =
                        (static_cast<uint32_t>(std::clamp(outA * 255.0f, 0.0f, 255.0f)) << 24) |
                        (static_cast<uint32_t>(std::clamp(outR, 0.0f, 255.0f)) << 16) |
                        (static_cast<uint32_t>(std::clamp(outG, 0.0f, 255.0f)) << 8) |
                        static_cast<uint32_t>(std::clamp(outB, 0.0f, 255.0f));
                }
            }
        }
    }

    HBITMAP maskBmp = CreateBitmap(kSize, kSize, 1, 1, nullptr);
    ICONINFO ii{};
    ii.fIcon = TRUE;
    ii.hbmColor = colorBmp;
    ii.hbmMask = maskBmp;
    HICON icon = CreateIconIndirect(&ii);

    DeleteObject(colorBmp);
    if (maskBmp) DeleteObject(maskBmp);
    return icon ? icon : LoadIconW(nullptr, IDI_APPLICATION);
}

void CopyWideTruncated(wchar_t* dst, size_t dstCount, const std::wstring& src) {
    if (dstCount == 0) return;
    const size_t maxCopy = dstCount - 1;
    const size_t len = (src.size() < maxCopy) ? src.size() : maxCopy;
    if (len > 0) {
        std::wmemcpy(dst, src.data(), len);
    }
    dst[len] = L'\0';
}

}  // namespace

TrayApp::TrayApp(
    HINSTANCE hInstance,
    RollingLogger& logger,
    ConfigStore& configStore,
    AutostartManager& autostartManager,
    ClipboardWriter& clipboardWriter,
    ClipboardReader& clipboardReader,
    RecoveryGuard& recoveryGuard)
    : hInstance_(hInstance),
      logger_(logger),
      configStore_(configStore),
      autostartManager_(autostartManager),
      clipboardWriter_(clipboardWriter),
      clipboardReader_(clipboardReader),
      recoveryGuard_(recoveryGuard) {}

TrayApp::~TrayApp() {
    RemoveTrayIcon();
    DestroyTrayIcons();
}

int TrayApp::Run() {
    config_ = configStore_.Load();
    bool autostartPathUpdated = false;
    const std::wstring currentExePath = AutostartManager::GetCurrentExecutablePath();
    if (!autostartManager_.SyncPathIfEnabled(currentExePath, &autostartPathUpdated)) {
        logger_.Warn("[开机自启] 检测到程序路径变化，自动更新注册表自启路径失败");
    } else if (autostartPathUpdated) {
        logger_.Info("[开机自启] 检测到程序路径变化，已自动更新注册表自启路径为: " + WideToUtf8(currentExePath));
    }

    logger_.Info(
        std::string("应用配置已加载: notify_on_clipboard=") +
        (config_.notifyOnClipboard ? "1" : "0") +
        ", autostart=" + (autostartManager_.IsEnabled() ? "1" : "0") +
        ", send_hotkey=" + WideToUtf8(FormatHotkeyDisplay(config_.sendHotkeyModifiers, config_.sendHotkeyVk)));

    CreateTrayIcons();
    wmTaskbarCreated_ = RegisterWindowMessageW(L"TaskbarCreated");

    WNDCLASSEXW wc{};
    wc.cbSize = sizeof(WNDCLASSEXW);
    wc.lpfnWndProc = &TrayApp::WndProcStatic;
    wc.hInstance = hInstance_;
    wc.lpszClassName = kWindowClassName;
    if (!RegisterClassExW(&wc) && GetLastError() != ERROR_CLASS_ALREADY_EXISTS) {
        logger_.Error("RegisterClassExW 失败, err=" + std::to_string(GetLastError()));
        return 1;
    }

    // 必须使用真实顶层隐藏窗口（非 HWND_MESSAGE），才能接收 WM_POWERBROADCAST 与 TaskbarCreated
    hwnd_ = CreateWindowExW(
        0,
        kWindowClassName,
        L"SeamlessInterconnectionHidden",
        WS_OVERLAPPED,
        0,
        0,
        0,
        0,
        nullptr,
        nullptr,
        hInstance_,
        this);
    if (!hwnd_) {
        logger_.Error("CreateWindowExW 失败, err=" + std::to_string(GetLastError()));
        return 1;
    }

    // 注册现代待机 (Modern Standby) 与 S3 睡眠唤醒通知
    powerNotify_ = RegisterSuspendResumeNotification(hwnd_, DEVICE_NOTIFY_WINDOW_HANDLE);
    if (powerNotify_) {
        logger_.Info("已注册系统睡眠/现代待机唤醒监听 (RegisterSuspendResumeNotification)");
    } else {
        logger_.Warn("RegisterSuspendResumeNotification 失败, err=" + std::to_string(GetLastError()));
    }

    AddTrayIcon();
    if (config_.HasSendHotkey()) {
        uint32_t err = 0;
        if (RegisterConfiguredHotkey(config_.sendHotkeyModifiers, config_.sendHotkeyVk, &err)) {
            logger_.Info(
                "[快捷键] 启动已注册全局投送快捷键: " +
                WideToUtf8(FormatHotkeyDisplay(config_.sendHotkeyModifiers, config_.sendHotkeyVk)));
        } else {
            const std::wstring label = FormatHotkeyDisplay(config_.sendHotkeyModifiers, config_.sendHotkeyVk);
            logger_.Warn(
                "[快捷键] 启动注册全局投送快捷键失败: " + WideToUtf8(label) +
                " (err=" + std::to_string(err) + ")");
            ShowTrayNotification(
                L"投送快捷键冲突",
                L"已配置的快捷键 " + label + L" 已被其他程序占用，请右键托盘图标重新设置。",
                NIIF_WARNING | NIIF_NOSOUND);
        }
    }
    RequestEnvironmentCheckAsync(/*allowBalloon=*/true);

    BleServerCallbacks callbacks;
    callbacks.onTextWritten = [this](const std::vector<uint8_t>& rawUtf8) {
        return HandleClipboardWriteFromBle(rawUtf8);
    };
    callbacks.onStatusChanged = [this](const BleStatusSnapshot& status) {
        HandleStatusUpdateFromBle(status);
    };
    callbacks.onSendTextFinished = [this](const SendTextOutcome& outcome) {
        HandleSendTextFinishedFromBle(outcome);
    };
    bleServer_ = std::make_unique<BleGattServer>(logger_, recoveryGuard_, std::move(callbacks));
    bleServer_->Start();

    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }

    shuttingDown_.store(true);
    if (settingsWaitThread_.joinable()) {
        settingsWaitThread_.join();
    }
    if (envCheckThread_.joinable()) {
        envCheckThread_.join();
    }
    if (bleServer_) {
        bleServer_->Stop();
        bleServer_.reset();
    }
    RemoveTrayIcon();
    DestroyTrayIcons();
    return static_cast<int>(msg.wParam);
}

LRESULT CALLBACK TrayApp::WndProcStatic(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    TrayApp* self = nullptr;
    if (msg == WM_NCCREATE) {
        auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
        self = static_cast<TrayApp*>(cs->lpCreateParams);
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(self));
        self->hwnd_ = hwnd;
    } else {
        self = reinterpret_cast<TrayApp*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    }
    if (self) {
        return self->HandleMessage(msg, wParam, lParam);
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

LRESULT TrayApp::HandleMessage(UINT msg, WPARAM wParam, LPARAM lParam) {
    if (wmTaskbarCreated_ != 0 && msg == wmTaskbarCreated_) {
        logger_.Info("检测到资源管理器重建任务栏 (TaskbarCreated)，重新添加托盘图标");
        trayAdded_ = false;
        AddTrayIcon();
        return 0;
    }

    switch (msg) {
        case WM_APP_TRAY: {
            const UINT trayEvent = LOWORD(lParam);
            if (trayEvent == WM_LBUTTONDBLCLK || trayEvent == WM_RBUTTONUP || trayEvent == WM_CONTEXTMENU) {
                ShowContextMenu();
            } else if (trayEvent == NIN_BALLOONUSERCLICK) {
                const ActiveBalloonKind clickedKind = lastBalloonKind_;
                lastBalloonKind_ = ActiveBalloonKind::None;
                if (clickedKind == ActiveBalloonKind::PairingNotifyDisabled) {
                    logger_.Info("[配对通知引导] 用户点击托盘通知，弹出操作指引");
                    PromptAndOpenPairingSettings();
                } else if (clickedKind == ActiveBalloonKind::BluetoothPowerSavingEnabled) {
                    logger_.Info("[蓝牙节能引导] 用户点击托盘通知，弹出操作指引");
                    PromptAndOpenBtPowerSettings();
                }
            }
            return 0;
        }

        case WM_APP_STATUS_UPDATE: {
            UpdateTrayIconAndTooltip();
            BleStatusSnapshot snap;
            {
                std::lock_guard<std::mutex> lock(statusMutex_);
                snap = currentStatus_;
            }
            if (snap.kind == BleStatusKind::Advertising) {
                RequestEnvironmentCheckAsync(/*allowBalloon=*/true);
            }
            return 0;
        }

        case WM_APP_ENV_CHECK_DONE: {
            std::unique_ptr<EnvCheckPayload> payload(reinterpret_cast<EnvCheckPayload*>(lParam));
            if (!payload) return 0;

            pairingNotifyEnabled_ = payload->pairingNotifyEnabled;
            if (pairingNotifyEnabled_) {
                if (pairingNotifyPromptShown_) {
                    logger_.Info("[配对通知检测] 检测到系统蓝牙配对通知已重新开启");
                    pairingNotifyPromptShown_ = false;
                }
            } else if (!pairingNotifyPromptShown_) {
                logger_.Warn(
                    "[配对通知检测] 检测到 HKCU\\Software\\Microsoft\\BluetoothAuthenticationAgent\\AcceptIncomingRequests=0，"
                    "新手机首次配对将无弹窗提示");
            }

            if (payload->btPowerSavingInstanceId.has_value()) {
                btPowerSavingInstanceId_ = *payload->btPowerSavingInstanceId;
                if (!btPowerSavingPromptShown_) {
                    logger_.Warn(
                        "[蓝牙节能检测] 检测到 USB 蓝牙适配器开启了 IdleInWorkingState，"
                        "空闲时可能触发假广播态: " + WideToUtf8(btPowerSavingInstanceId_));
                }
            } else {
                if (btPowerSavingPromptShown_) {
                    logger_.Info("[蓝牙节能检测] 检测到 USB 蓝牙适配器节能断电已关闭或不适用");
                    btPowerSavingPromptShown_ = false;
                }
                btPowerSavingInstanceId_.clear();
            }

            // 两个异常同时存在时优先提示一条，避免连续覆盖气泡点击状态；托盘菜单会同时展示两项入口。
            if (payload->allowBalloon) {
                if (!pairingNotifyEnabled_ && !pairingNotifyPromptShown_) {
                    pairingNotifyPromptShown_ = true;
                    lastBalloonKind_ = ActiveBalloonKind::PairingNotifyDisabled;
                    ShowTrayNotification(
                        L"系统已关闭蓝牙配对通知",
                        L"新手机将无法配对。点击此通知查看设置指引并开启「当新的蓝牙设备要连接时通知我」。",
                        NIIF_WARNING | NIIF_NOSOUND);
                } else if (!btPowerSavingInstanceId_.empty() && !btPowerSavingPromptShown_) {
                    btPowerSavingPromptShown_ = true;
                    lastBalloonKind_ = ActiveBalloonKind::BluetoothPowerSavingEnabled;
                    ShowTrayNotification(
                        L"蓝牙适配器已开启节能断电",
                        L"空闲时可能导致假广播。点击此通知查看设置指引并关闭「允许计算机关闭此设备以节约电源」。",
                        NIIF_WARNING | NIIF_NOSOUND);
                }
            }
            return 0;
        }

        case WM_APP_REFRESH_ENV_REQUEST:
            RequestEnvironmentCheckAsync(/*allowBalloon=*/false);
            return 0;

        case WM_APP_SEND_TEXT_DONE: {
            std::unique_ptr<SendTextOutcome> outcome(reinterpret_cast<SendTextOutcome*>(lParam));
            if (!outcome) return 0;
            if (outcome->kind == SendTextResultKind::Success) {
                const std::wstring body =
                    outcome->preview + L" (" + std::to_wstring(outcome->rawBytes) + L" B)";
                lastBalloonKind_ = ActiveBalloonKind::Clipboard;
                ShowTrayNotification(L"已发送到手机", body);
            } else {
                const std::wstring detail =
                    outcome->detail.empty() ? L"发送到手机失败，请稍后重试" : outcome->detail;
                ShowTrayNotification(L"投送到手机失败", detail, NIIF_WARNING | NIIF_NOSOUND);
            }
            return 0;
        }

        case WM_HOTKEY:
            if (static_cast<int>(wParam) == kHotkeySendClipboardId) {
                TriggerSendClipboardToPhone();
            }
            return 0;

        case WM_APP_CLIPBOARD_WRITE: {
            auto* payload = reinterpret_cast<ClipboardDispatchPayload*>(lParam);
            if (!payload) return 0;
            const auto res = clipboardWriter_.WriteUnicodeText(hwnd_, payload->text);
            payload->success = res.success;
            if (res.success) {
                const std::wstring preview = BuildNotificationPreview(payload->text, 40);
                logger_.Info(
                    "[手机 -> 电脑] 已写入剪贴板 (" + std::to_string(payload->rawBytes) +
                    " B, 尝试=" + std::to_string(res.attemptsUsed) + " 次): " +
                    WideToUtf8(preview));
                if (config_.notifyOnClipboard) {
                    const std::wstring body =
                        preview + L" (" + std::to_wstring(payload->rawBytes) + L" B)";
                    lastBalloonKind_ = ActiveBalloonKind::Clipboard;
                    ShowTrayNotification(L"已收到手机剪贴板", body);
                }
            } else {
                logger_.Error(
                    "[手机 -> 电脑] 写入剪贴板失败 (" + std::to_string(payload->rawBytes) +
                    " B, 重试 " + std::to_string(res.attemptsUsed) +
                    " 次均失败, lastError=" + std::to_string(res.lastError) + ")");
            }
            return 1;
        }

        case WM_COMMAND:
            OnCommand(LOWORD(wParam));
            return 0;

        case WM_POWERBROADCAST:
            OnPowerBroadcast(wParam);
            return TRUE;

        case WM_TIMER:
            if (wParam == kTimerWakeDebounce) {
                KillTimer(hwnd_, kTimerWakeDebounce);
                if (recoveryGuard_.ConsumeWakeIfDue(GetTickCount64())) {
                    logger_.Info("[睡眠唤醒] 防抖窗口已到，触发重建 GATT 服务与重启广播（不触碰蓝牙总开关）");
                    if (bleServer_) {
                        bleServer_->RequestRestartService("系统睡眠/现代待机唤醒");
                    }
                }
            }
            return 0;

        case WM_DEVICECHANGE:
            if (wParam == DBT_DEVNODES_CHANGED) {
                if (bleServer_) {
                    bleServer_->NotifyDeviceChange();
                }
                RequestEnvironmentCheckAsync(/*allowBalloon=*/true);
            }
            return TRUE;

        case WM_CLOSE:
            shuttingDown_.store(true);
            DestroyWindow(hwnd_);
            return 0;

        case WM_DESTROY:
            UnregisterSendHotkey();
            KillTimer(hwnd_, kTimerWakeDebounce);
            if (powerNotify_) {
                UnregisterSuspendResumeNotification(powerNotify_);
                powerNotify_ = nullptr;
            }
            RemoveTrayIcon();
            PostQuitMessage(0);
            return 0;

        default:
            return DefWindowProcW(hwnd_, msg, wParam, lParam);
    }
}

void TrayApp::CreateTrayIcons() {
    iconGreen_ = CreateA2StatusIcon(hInstance_, 0x12, 0xB7, 0x6A);  // 已连接：A2 + 绿色圆点
    iconBlue_ = CreateA2StatusIcon(hInstance_, 0x2E, 0x7C, 0xF6);   // 广播等待/处理中：A2 + 蓝色圆点
    iconGray_ = CreateA2StatusIcon(hInstance_, 0x8C, 0x95, 0x9F);   // 蓝牙未开/异常：A2 + 灰色圆点
}

void TrayApp::DestroyTrayIcons() {
    if (iconGreen_) { DestroyIcon(iconGreen_); iconGreen_ = nullptr; }
    if (iconBlue_) { DestroyIcon(iconBlue_); iconBlue_ = nullptr; }
    if (iconGray_) { DestroyIcon(iconGray_); iconGray_ = nullptr; }
}

HICON TrayApp::IconForStatus(BleStatusKind kind) const {
    switch (kind) {
        case BleStatusKind::Connected:
            return iconGreen_;
        case BleStatusKind::BluetoothOff:
        case BleStatusKind::NoAdapter:
        case BleStatusKind::Error:
            return iconGray_;
        default:
            return iconBlue_;
    }
}

bool TrayApp::AddTrayIcon() {
    if (!hwnd_ || trayAdded_) {
        return trayAdded_;
    }
    BleStatusSnapshot snap;
    {
        std::lock_guard<std::mutex> lock(statusMutex_);
        snap = currentStatus_;
    }

    NOTIFYICONDATAW nid{};
    nid.cbSize = sizeof(NOTIFYICONDATAW);
    nid.hWnd = hwnd_;
    nid.uID = kTrayIconId;
    nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP | NIF_SHOWTIP;
    nid.uCallbackMessage = WM_APP_TRAY;
    nid.hIcon = IconForStatus(snap.kind);
    CopyWideTruncated(nid.szTip, ARRAYSIZE(nid.szTip), L"无感互联 - " + snap.displayText);

    if (Shell_NotifyIconW(NIM_ADD, &nid)) {
        nid.uVersion = NOTIFYICON_VERSION_4;
        Shell_NotifyIconW(NIM_SETVERSION, &nid);
        trayAdded_ = true;
        // 切到 VERSION_4 后再补发一次带 NIF_SHOWTIP 的修改，确保悬停提示立即生效
        UpdateTrayIconAndTooltip();
        return true;
    }
    logger_.Warn("Shell_NotifyIconW(NIM_ADD) 失败");
    return false;
}

void TrayApp::RemoveTrayIcon() {
    if (!trayAdded_ || !hwnd_) {
        return;
    }
    NOTIFYICONDATAW nid{};
    nid.cbSize = sizeof(NOTIFYICONDATAW);
    nid.hWnd = hwnd_;
    nid.uID = kTrayIconId;
    Shell_NotifyIconW(NIM_DELETE, &nid);
    trayAdded_ = false;
}

void TrayApp::UpdateTrayIconAndTooltip() {
    if (!hwnd_) return;
    if (!trayAdded_) {
        AddTrayIcon();
        return;
    }
    BleStatusSnapshot snap;
    {
        std::lock_guard<std::mutex> lock(statusMutex_);
        snap = currentStatus_;
    }

    NOTIFYICONDATAW nid{};
    nid.cbSize = sizeof(NOTIFYICONDATAW);
    nid.hWnd = hwnd_;
    nid.uID = kTrayIconId;
    nid.uFlags = NIF_ICON | NIF_TIP | NIF_SHOWTIP;
    nid.hIcon = IconForStatus(snap.kind);
    CopyWideTruncated(nid.szTip, ARRAYSIZE(nid.szTip), L"无感互联 - " + snap.displayText);
    Shell_NotifyIconW(NIM_MODIFY, &nid);
}

void TrayApp::ShowTrayNotification(
    const std::wstring& title,
    const std::wstring& body,
    DWORD infoFlags) {
    if (!trayAdded_ || !hwnd_) return;
    NOTIFYICONDATAW nid{};
    nid.cbSize = sizeof(NOTIFYICONDATAW);
    nid.hWnd = hwnd_;
    nid.uID = kTrayIconId;
    nid.uFlags = NIF_INFO;
    nid.dwInfoFlags = infoFlags;
    CopyWideTruncated(nid.szInfoTitle, ARRAYSIZE(nid.szInfoTitle), title);
    CopyWideTruncated(nid.szInfo, ARRAYSIZE(nid.szInfo), body);
    Shell_NotifyIconW(NIM_MODIFY, &nid);
}

void TrayApp::RequestEnvironmentCheckAsync(bool allowBalloon) {
    if (shuttingDown_.load() || !hwnd_) {
        return;
    }
    bool expected = false;
    if (!envCheckRunning_.compare_exchange_strong(expected, true)) {
        return;
    }
    if (envCheckThread_.joinable()) {
        envCheckThread_.join();
    }

    HWND targetHwnd = hwnd_;
    envCheckThread_ = std::thread([this, targetHwnd, allowBalloon]() {
        auto payload = std::make_unique<EnvCheckPayload>();
        payload->pairingNotifyEnabled = IsBluetoothPairingNotificationEnabled();
        payload->btPowerSavingInstanceId = FindBluetoothPowerSavingEnabledInstanceId();
        payload->allowBalloon = allowBalloon;

        if (!shuttingDown_.load() && targetHwnd) {
            if (PostMessageW(targetHwnd, WM_APP_ENV_CHECK_DONE, 0, reinterpret_cast<LPARAM>(payload.get()))) {
                payload.release();
            }
        }
        envCheckRunning_.store(false);
    });
}

void TrayApp::WaitProcessAndRefreshEnvAsync(HANDLE processHandle) {
    if (!processHandle) {
        return;
    }
    if (settingsWaitThread_.joinable()) {
        settingsWaitThread_.join();
    }
    HWND targetHwnd = hwnd_;
    settingsWaitThread_ = std::thread([this, targetHwnd, processHandle]() {
        while (!shuttingDown_.load() && WaitForSingleObject(processHandle, 200) == WAIT_TIMEOUT) {
        }
        CloseHandle(processHandle);
        if (!shuttingDown_.load() && targetHwnd) {
            PostMessageW(targetHwnd, WM_APP_REFRESH_ENV_REQUEST, 0, 0);
        }
    });
}

void TrayApp::PromptAndOpenPairingSettings() {
    const int choice = MessageBoxW(
        hwnd_,
        L"即将打开系统「蓝牙设置」窗口，请按以下步骤操作：\n\n"
        L"1. 在「选项」标签页找到「连接」区域；\n"
        L"2. 勾选「当新的蓝牙设备要连接时通知我」；\n"
        L"3. 点击「确定」保存设置。\n\n"
        L"是否立即前往设置？",
        L"开启系统蓝牙配对通知",
        MB_OKCANCEL | MB_ICONINFORMATION);
    if (choice != IDOK) {
        return;
    }
    if (!OpenBluetoothPairingSettings(hwnd_)) {
        logger_.Warn("[配对通知引导] 打开 bthprops.cpl 失败");
        ShowTrayNotification(
            L"无法打开蓝牙设置",
            L"请手动在 Windows 控制面板或设置中打开「蓝牙设置」并勾选配对通知。",
            NIIF_WARNING | NIIF_NOSOUND);
    }
    RequestEnvironmentCheckAsync(/*allowBalloon=*/false);
}

void TrayApp::PromptAndOpenBtPowerSettings() {
    const int choice = MessageBoxW(
        hwnd_,
        L"即将打开蓝牙适配器属性窗口，请按以下步骤操作：\n\n"
        L"1. 切换到「电源管理」标签页；\n"
        L"2. 取消勾选「允许计算机关闭此设备以节约电源」；\n"
        L"3. 点击「确定」保存设置。\n\n"
        L"提示：若未看到「电源管理」标签页，说明当前账户权限不足，请以管理员身份打开「设备管理器」修改。\n\n"
        L"是否立即前往设置？",
        L"关闭蓝牙适配器节能断电",
        MB_OKCANCEL | MB_ICONINFORMATION);
    if (choice != IDOK) {
        return;
    }
    HANDLE procHandle = nullptr;
    if (!OpenBluetoothPowerSavingSettings(hwnd_, btPowerSavingInstanceId_, &procHandle)) {
        logger_.Warn("[蓝牙节能引导] 打开蓝牙适配器属性窗口失败");
        ShowTrayNotification(
            L"无法打开设备属性窗口",
            L"请手动打开「设备管理器」，在蓝牙适配器属性的「电源管理」中取消勾选节能。",
            NIIF_WARNING | NIIF_NOSOUND);
        return;
    }
    if (procHandle) {
        WaitProcessAndRefreshEnvAsync(procHandle);
    } else {
        RequestEnvironmentCheckAsync(/*allowBalloon=*/false);
    }
}

void TrayApp::ShowContextMenu() {
    HMENU menu = CreatePopupMenu();
    if (!menu) return;

    BleStatusSnapshot snap;
    {
        std::lock_guard<std::mutex> lock(statusMutex_);
        snap = currentStatus_;
    }
    const bool autostartOn = autostartManager_.IsEnabled();
    // HKCU 单键值查询耗时极短，直接读取可确保从 bthprops.cpl 返回后首次右键即同步。
    pairingNotifyEnabled_ = IsBluetoothPairingNotificationEnabled();

    const std::wstring statusLabel = BuildNotificationPreview(snap.displayText, 32);
    AppendMenuW(menu, MF_STRING | MF_GRAYED, IDM_STATUS, statusLabel.c_str());
    if (!pairingNotifyEnabled_) {
        AppendMenuW(menu, MF_STRING, IDM_OPEN_PAIRING_SETTINGS, L"蓝牙配对通知未开启（前往开启...）");
    }
    if (!btPowerSavingInstanceId_.empty()) {
        AppendMenuW(menu, MF_STRING, IDM_OPEN_BT_POWER_SETTINGS, L"蓝牙节能断电已开启（前往关闭...）");
    }
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    const std::wstring hotkeyMenuText = config_.HasSendHotkey()
        ? (L"设置投送快捷键 (" + FormatHotkeyDisplay(config_.sendHotkeyModifiers, config_.sendHotkeyVk) + L")...")
        : L"设置投送快捷键（未设置）...";
    AppendMenuW(menu, MF_STRING, IDM_SET_SEND_HOTKEY, hotkeyMenuText.c_str());
    AppendMenuW(
        menu,
        MF_STRING | (config_.notifyOnClipboard ? MF_CHECKED : MF_UNCHECKED),
        IDM_TOGGLE_NOTIFY,
        L"收到剪贴板时弹通知");
    AppendMenuW(
        menu,
        MF_STRING | (autostartOn ? MF_CHECKED : MF_UNCHECKED),
        IDM_TOGGLE_AUTOSTART,
        L"开机自启动");
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);

    const bool canRestartBle =
        snap.kind != BleStatusKind::NoAdapter &&
        snap.kind != BleStatusKind::BluetoothOff &&
        snap.kind != BleStatusKind::ResettingRadio &&
        snap.kind != BleStatusKind::Rebuilding;
    const bool canResetBt =
        snap.kind != BleStatusKind::NoAdapter &&
        snap.kind != BleStatusKind::ResettingRadio &&
        snap.kind != BleStatusKind::Rebuilding;

    AppendMenuW(
        menu,
        MF_STRING | (canRestartBle ? MF_ENABLED : MF_GRAYED),
        IDM_RESTART_BLE,
        L"重启蓝牙接收服务");
    AppendMenuW(
        menu,
        MF_STRING | (canResetBt ? MF_ENABLED : MF_GRAYED),
        IDM_RESET_BLUETOOTH,
        L"重置电脑蓝牙...");
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(menu, MF_STRING, IDM_OPEN_LOG, L"打开日志");
    const std::wstring infoLabel = L"本机：" + GetLocalComputerNameText() + L"  " + kAppVersionText;
    AppendMenuW(menu, MF_STRING | MF_GRAYED, IDM_INFO, infoLabel.c_str());
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(menu, MF_STRING, IDM_EXIT, L"退出");

    POINT pt{};
    GetCursorPos(&pt);
    SetForegroundWindow(hwnd_);
    TrackPopupMenuEx(
        menu,
        TPM_RIGHTBUTTON | TPM_BOTTOMALIGN | TPM_LEFTALIGN,
        pt.x,
        pt.y,
        hwnd_,
        nullptr);
    PostMessageW(hwnd_, WM_NULL, 0, 0);
    DestroyMenu(menu);

    // 菜单关闭后在后台刷新一次环境缓存，确保状态变更能在下次打开菜单时及时反映。
    RequestEnvironmentCheckAsync(/*allowBalloon=*/false);
}

void TrayApp::OnCommand(UINT cmdId) {
    switch (cmdId) {
        case IDM_TOGGLE_NOTIFY: {
            config_.notifyOnClipboard = !config_.notifyOnClipboard;
            const bool saved = configStore_.Save(config_);
            logger_.Info(
                std::string("[托盘菜单] 切换通知开关 -> ") +
                (config_.notifyOnClipboard ? "开启" : "关闭") +
                (saved ? " (已保存)" : " (保存失败)"));
            if (!saved) {
                ShowTrayNotification(
                    L"保存设置失败",
                    L"无法写入配置文件，本次修改在重启后可能失效。",
                    NIIF_WARNING | NIIF_NOSOUND);
            }
            break;
        }
        case IDM_TOGGLE_AUTOSTART: {
            const bool target = !autostartManager_.IsEnabled();
            const std::wstring exePath = AutostartManager::GetCurrentExecutablePath();
            const bool ok = autostartManager_.SetEnabled(target, exePath);
            logger_.Info(
                std::string("[托盘菜单] 切换开机自启动 -> ") +
                (target ? "开启" : "关闭") +
                (ok ? " (成功)" : " (失败)"));
            if (!ok) {
                ShowTrayNotification(
                    L"设置开机自启动失败",
                    L"写入注册表自启动项被拒绝，请检查系统权限或安全软件拦截。",
                    NIIF_WARNING | NIIF_NOSOUND);
            }
            break;
        }
        case IDM_RESTART_BLE:
            logger_.Info("[托盘菜单] 用户点击「重启蓝牙接收服务」");
            if (bleServer_) {
                bleServer_->RequestRestartService("托盘手动重启 BLE 服务");
            }
            break;

        case IDM_RESET_BLUETOOTH: {
            logger_.Info("[托盘菜单] 用户点击「重置电脑蓝牙...」，弹出二次确认");
            const int confirm = MessageBoxW(
                hwnd_,
                L"重置电脑蓝牙将暂时关闭系统蓝牙开关约 2 秒后再重新开启。\n\n"
                L"这会断开当前电脑上所有已连接的蓝牙设备（如蓝牙鼠标、键盘、耳机等），是否继续？",
                L"确认重置电脑蓝牙",
                MB_YESNO | MB_ICONWARNING | MB_DEFBUTTON2);
            if (confirm == IDYES) {
                logger_.Info("[托盘菜单] 用户确认「重置电脑蓝牙」");
                if (bleServer_) {
                    bleServer_->RequestResetBluetoothRadio();
                }
            } else {
                logger_.Info("[托盘菜单] 用户取消「重置电脑蓝牙」");
            }
            break;
        }

        case IDM_OPEN_LOG: {
            logger_.Info("[托盘菜单] 用户点击「打开日志」");
            const auto logPath = logger_.LogFilePath();
            ShellExecuteW(hwnd_, L"open", logPath.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
            break;
        }
        case IDM_OPEN_PAIRING_SETTINGS:
            logger_.Info("[托盘菜单] 用户点击「蓝牙配对通知未开启（前往开启...）」");
            PromptAndOpenPairingSettings();
            break;

        case IDM_OPEN_BT_POWER_SETTINGS:
            logger_.Info("[托盘菜单] 用户点击「蓝牙节能断电已开启（前往关闭...）」");
            PromptAndOpenBtPowerSettings();
            break;

        case IDM_SET_SEND_HOTKEY:
            logger_.Info("[托盘菜单] 用户点击「设置投送快捷键...」");
            OpenHotkeySettingsDialog();
            break;

        case IDM_EXIT:
            logger_.Info("[托盘菜单] 用户点击「退出」");
            PostMessageW(hwnd_, WM_CLOSE, 0, 0);
            break;

        default:
            break;
    }
}

void TrayApp::OnPowerBroadcast(WPARAM powerEvent) {
    if (powerEvent == PBT_APMSUSPEND) {
        logger_.Info("[电源事件] 系统即将进入睡眠/现代待机 (PBT_APMSUSPEND)");
        return;
    }
    if (powerEvent == PBT_APMRESUMEAUTOMATIC || powerEvent == PBT_APMRESUMESUSPEND) {
        const char* name =
            (powerEvent == PBT_APMRESUMEAUTOMATIC) ? "PBT_APMRESUMEAUTOMATIC" : "PBT_APMRESUMESUSPEND";
        const uint64_t delayMs = recoveryGuard_.RecordWakeSignal(GetTickCount64());
        logger_.Info(
            std::string("[电源事件] 收到系统唤醒 (") + name + ")，" +
            std::to_string(delayMs) + "ms 后重建 GATT 服务与广播");
        SetTimer(hwnd_, kTimerWakeDebounce, static_cast<UINT>(delayMs), nullptr);
    }
}

bool TrayApp::HandleClipboardWriteFromBle(const std::vector<uint8_t>& rawUtf8) {
    if (shuttingDown_.load() || !hwnd_) {
        return false;
    }
    ClipboardDispatchPayload payload;
    payload.text = Utf8BytesToWide(rawUtf8.data(), rawUtf8.size());
    payload.rawBytes = rawUtf8.size();

    DWORD_PTR msgResult = 0;
    const LRESULT sent = SendMessageTimeoutW(
        hwnd_,
        WM_APP_CLIPBOARD_WRITE,
        0,
        reinterpret_cast<LPARAM>(&payload),
        SMTO_ABORTIFHUNG | SMTO_BLOCK,
        1500,
        &msgResult);
    if (sent == 0) {
        logger_.Error("投递剪贴板写入到主线程超时或失败, err=" + std::to_string(GetLastError()));
        return false;
    }
    return payload.success;
}

void TrayApp::HandleStatusUpdateFromBle(const BleStatusSnapshot& status) {
    {
        std::lock_guard<std::mutex> lock(statusMutex_);
        currentStatus_ = status;
    }
    if (!shuttingDown_.load() && hwnd_) {
        PostMessageW(hwnd_, WM_APP_STATUS_UPDATE, 0, 0);
    }
}

void TrayApp::HandleSendTextFinishedFromBle(const SendTextOutcome& outcome) {
    if (shuttingDown_.load() || !hwnd_) {
        return;
    }
    auto copy = std::make_unique<SendTextOutcome>(outcome);
    if (PostMessageW(hwnd_, WM_APP_SEND_TEXT_DONE, 0, reinterpret_cast<LPARAM>(copy.get()))) {
        copy.release();
    }
}

bool TrayApp::RegisterConfiguredHotkey(uint32_t modifiers, uint32_t vk, uint32_t* outError) {
    if (outError) {
        *outError = 0;
    }
    UnregisterSendHotkey();
    if (modifiers == 0 || vk == 0 || !hwnd_) {
        return true;
    }
    if (RegisterHotKey(hwnd_, kHotkeySendClipboardId, modifiers | MOD_NOREPEAT, vk)) {
        sendHotkeyRegistered_ = true;
        return true;
    }
    if (outError) {
        *outError = GetLastError();
    }
    return false;
}

void TrayApp::UnregisterSendHotkey() {
    if (sendHotkeyRegistered_ && hwnd_) {
        UnregisterHotKey(hwnd_, kHotkeySendClipboardId);
        sendHotkeyRegistered_ = false;
    }
}

void TrayApp::OpenHotkeySettingsDialog() {
    if (hotkeyDialogOpen_ || shuttingDown_.load()) {
        return;
    }
    hotkeyDialogOpen_ = true;

    const uint32_t oldMods = config_.sendHotkeyModifiers;
    const uint32_t oldVk = config_.sendHotkeyVk;
    // 打开设置窗口期间先暂停旧快捷键，避免录入时直接触发投送
    UnregisterSendHotkey();

    const auto result = ShowHotkeySettingsDialog(
        hInstance_,
        hwnd_,
        oldMods,
        oldVk,
        [this](uint32_t newMods, uint32_t newVk, std::wstring& outErr) -> bool {
            if (newMods == 0 && newVk == 0) {
                UnregisterSendHotkey();
                return true;
            }
            uint32_t winErr = 0;
            if (!RegisterConfiguredHotkey(newMods, newVk, &winErr)) {
                if (winErr == ERROR_HOTKEY_ALREADY_REGISTERED) {
                    outErr = L"该快捷键已被系统或其他程序占用，请更换组合键。";
                } else {
                    outErr = L"注册快捷键失败（系统错误码 " + std::to_wstring(winErr) + L"），请更换组合键。";
                }
                return false;
            }
            return true;
        });

    hotkeyDialogOpen_ = false;

    if (result.accepted) {
        config_.sendHotkeyModifiers = result.modifiers;
        config_.sendHotkeyVk = result.vk;
        const bool saved = configStore_.Save(config_);
        const std::wstring display = FormatHotkeyDisplay(config_.sendHotkeyModifiers, config_.sendHotkeyVk);
        logger_.Info(
            "[快捷键] 更新投送快捷键 -> " + WideToUtf8(display) +
            (saved ? " (已保存)" : " (保存失败)"));
        if (!saved) {
            ShowTrayNotification(
                L"保存快捷键失败",
                L"快捷键当前已生效，但写入配置文件失败，重启后可能失效。",
                NIIF_WARNING | NIIF_NOSOUND);
        }
    } else if (oldMods != 0 && oldVk != 0) {
        // 取消设置时恢复原有快捷键
        uint32_t err = 0;
        if (!RegisterConfiguredHotkey(oldMods, oldVk, &err)) {
            logger_.Warn("[快捷键] 恢复原快捷键失败, err=" + std::to_string(err));
        }
    }
}

void TrayApp::TriggerSendClipboardToPhone() {
    if (shuttingDown_.load() || hotkeyDialogOpen_ || !bleServer_) {
        return;
    }
    const auto readRes = clipboardReader_.ReadUnicodeText(hwnd_);
    if (readRes.status == ClipboardReadStatus::EmptyOrNonText) {
        logger_.Info("[电脑 -> 手机] 触发投送但剪贴板为空或非文本");
        ShowTrayNotification(L"无法投送到手机", L"当前剪贴板无文本内容。", NIIF_WARNING | NIIF_NOSOUND);
        return;
    }
    if (readRes.status == ClipboardReadStatus::LockFailed) {
        logger_.Warn(
            "[电脑 -> 手机] 读取剪贴板失败（重试 " + std::to_string(readRes.attemptsUsed) +
            " 次, lastError=" + std::to_string(readRes.lastError) + "）");
        ShowTrayNotification(L"无法投送到手机", L"剪贴板正被其他程序占用，请稍后重试。", NIIF_WARNING | NIIF_NOSOUND);
        return;
    }

    const std::string utf8 = WideToUtf8(readRes.text);
    if (utf8.empty()) {
        ShowTrayNotification(L"无法投送到手机", L"当前剪贴板无文本内容。", NIIF_WARNING | NIIF_NOSOUND);
        return;
    }
    if (utf8.size() > kMaxMessageBytes) {
        logger_.Warn(
            "[电脑 -> 手机] 剪贴板文本超过 16 KB 上限 (" + std::to_string(utf8.size()) + " B)");
        ShowTrayNotification(
            L"无法投送到手机",
            L"剪贴板文本超过 16 KB 上限（当前 " + std::to_wstring(utf8.size()) + L" B），暂不支持蓝牙投送。",
            NIIF_WARNING | NIIF_NOSOUND);
        return;
    }

    std::vector<uint8_t> rawUtf8(utf8.begin(), utf8.end());
    const std::wstring preview = BuildNotificationPreview(readRes.text, 40);
    bleServer_->RequestSendText(std::move(rawUtf8), preview);
}

}  // namespace seamless
