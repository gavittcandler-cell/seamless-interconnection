#include "autostart_manager.h"
#include "clipboard_reader.h"
#include "clipboard_writer.h"
#include "config_store.h"
#include "recovery_guard.h"
#include "rolling_logger.h"
#include "single_instance.h"
#include "tray_app.h"
#include "utf8_util.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <winrt/base.h>

int WINAPI wWinMain(HINSTANCE hInstance, HINSTANCE, PWSTR, int) {
    // 开启高 DPI 感知，确保托盘右键菜单在高分屏上清晰锐利
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);

    // 主窗口线程使用单线程套间 (STA) 以配合 Win32 托盘、剪贴板和 Shell API
    winrt::init_apartment(winrt::apartment_type::single_threaded);

    const auto appDataDir = seamless::GetDefaultAppDataDir();
    seamless::RollingLogger logger(appDataDir / L"seamless.log");

    seamless::SingleInstanceGuard singleInstance(
        L"Local\\SeamlessInterconnection_Windows_SingleInstance");
    if (!singleInstance.Acquired()) {
        logger.Info("检测到已有 SeamlessWindows 实例运行，本次启动直接退出");
        winrt::uninit_apartment();
        return 0;
    }

    logger.Info("==================================================");
    logger.Info("SeamlessWindows (M6) 启动, exe=" +
                seamless::WideToUtf8(seamless::AutostartManager::GetCurrentExecutablePath()));

    seamless::ConfigStore configStore(appDataDir / L"config.ini");
    seamless::AutostartManager autostartManager;
    seamless::Win32ClipboardBackend clipboardBackend;
    seamless::ClipboardWriter clipboardWriter(clipboardBackend);
    seamless::Win32ClipboardReadBackend clipboardReadBackend;
    seamless::ClipboardReader clipboardReader(clipboardReadBackend);
    seamless::RecoveryGuard recoveryGuard;

    seamless::TrayApp app(
        hInstance,
        logger,
        configStore,
        autostartManager,
        clipboardWriter,
        clipboardReader,
        recoveryGuard);
    const int exitCode = app.Run();

    logger.Info("SeamlessWindows 已正常退出, exitCode=" + std::to_string(exitCode));
    winrt::uninit_apartment();
    return exitCode;
}
