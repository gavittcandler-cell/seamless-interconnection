#pragma once

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <shellapi.h>

#include <cstdint>
#include <string>

namespace seamless {

inline constexpr const wchar_t* kBtAuthAgentRegSubKey =
    L"Software\\Microsoft\\BluetoothAuthenticationAgent";
inline constexpr const wchar_t* kBtAcceptIncomingValue = L"AcceptIncomingRequests";

// 检测 Windows「当新的蓝牙设备要连接时通知我」开关状态：
// - 注册表项不存在、无法打开或值非 0：视为正常开启（返回 true）
// - 注册表项存在且为 REG_DWORD 0：视为已关闭（返回 false）
inline bool IsBluetoothPairingNotificationEnabled(
    const std::wstring& subKey = kBtAuthAgentRegSubKey,
    const std::wstring& valueName = kBtAcceptIncomingValue) {
    HKEY key = nullptr;
    const LONG openStatus = RegOpenKeyExW(
        HKEY_CURRENT_USER,
        subKey.c_str(),
        0,
        KEY_QUERY_VALUE,
        &key);
    if (openStatus != ERROR_SUCCESS || !key) {
        return true;
    }

    DWORD valueType = 0;
    DWORD valueData = 1;
    DWORD dataSize = sizeof(valueData);
    const LONG queryStatus = RegQueryValueExW(
        key,
        valueName.c_str(),
        nullptr,
        &valueType,
        reinterpret_cast<LPBYTE>(&valueData),
        &dataSize);
    RegCloseKey(key);

    if (queryStatus != ERROR_SUCCESS) {
        return true;
    }
    if (valueType == REG_DWORD && dataSize == sizeof(DWORD)) {
        return valueData != 0;
    }
    return true;
}

// 打开 Windows 经典「蓝牙设置」对话框（bthprops.cpl），普通用户权限即可勾选并立即生效。
inline bool OpenBluetoothPairingSettings(HWND hwnd) {
    const HINSTANCE result = ShellExecuteW(
        hwnd,
        L"open",
        L"control.exe",
        L"bthprops.cpl",
        nullptr,
        SW_SHOWNORMAL);
    return reinterpret_cast<intptr_t>(result) > 32;
}

}  // namespace seamless
