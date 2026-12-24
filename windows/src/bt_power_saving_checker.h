#pragma once

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <setupapi.h>
#include <devguid.h>
#include <shellapi.h>

#include <cwchar>
#include <optional>
#include <string>

namespace seamless {

inline constexpr const wchar_t* kBtPowerWdfSubKeySuffix = L"\\Device Parameters\\WDF";
inline constexpr const wchar_t* kBtIdleInWorkingStateValue = L"IdleInWorkingState";

// 检测指定设备 WDF 注册表子键下是否开启了空闲节能断电（IdleInWorkingState != 0）。
// 子键不存在、值不存在或值为 0 时均返回 false，避免在不支持该选项的设备上误报。
inline bool IsWdfIdleInWorkingStateEnabled(
    HKEY rootKey,
    const std::wstring& wdfSubKey) {
    HKEY key = nullptr;
    const LONG openStatus = RegOpenKeyExW(
        rootKey,
        wdfSubKey.c_str(),
        0,
        KEY_QUERY_VALUE,
        &key);
    if (openStatus != ERROR_SUCCESS || !key) {
        return false;
    }

    DWORD valueType = 0;
    DWORD valueData = 0;
    DWORD dataSize = sizeof(valueData);
    const LONG queryStatus = RegQueryValueExW(
        key,
        kBtIdleInWorkingStateValue,
        nullptr,
        &valueType,
        reinterpret_cast<LPBYTE>(&valueData),
        &dataSize);
    RegCloseKey(key);

    if (queryStatus != ERROR_SUCCESS) {
        return false;
    }
    if (valueType == REG_DWORD && dataSize == sizeof(DWORD)) {
        return valueData != 0;
    }
    return false;
}

// 枚举当前在位的 BTHUSB 蓝牙适配器，若存在开启了 IdleInWorkingState 的设备则返回其 DeviceInstanceId。
inline std::optional<std::wstring> FindBluetoothPowerSavingEnabledInstanceId() {
    HDEVINFO devInfoSet = SetupDiGetClassDevsW(
        &GUID_DEVCLASS_BLUETOOTH,
        nullptr,
        nullptr,
        DIGCF_PRESENT);
    if (devInfoSet == INVALID_HANDLE_VALUE) {
        return std::nullopt;
    }

    std::optional<std::wstring> matchedInstanceId;
    SP_DEVINFO_DATA devInfoData{};
    devInfoData.cbSize = sizeof(SP_DEVINFO_DATA);

    for (DWORD index = 0; SetupDiEnumDeviceInfo(devInfoSet, index, &devInfoData); ++index) {
        wchar_t serviceBuf[64]{};
        DWORD regType = 0;
        if (!SetupDiGetDeviceRegistryPropertyW(
                devInfoSet,
                &devInfoData,
                SPDRP_SERVICE,
                &regType,
                reinterpret_cast<PBYTE>(serviceBuf),
                sizeof(serviceBuf),
                nullptr)) {
            continue;
        }
        if (_wcsicmp(serviceBuf, L"BTHUSB") != 0) {
            continue;
        }

        wchar_t instanceIdBuf[512]{};
        if (!SetupDiGetDeviceInstanceIdW(
                devInfoSet,
                &devInfoData,
                instanceIdBuf,
                ARRAYSIZE(instanceIdBuf),
                nullptr)) {
            continue;
        }

        const std::wstring wdfSubKey =
            std::wstring(L"SYSTEM\\CurrentControlSet\\Enum\\") +
            instanceIdBuf +
            kBtPowerWdfSubKeySuffix;
        if (IsWdfIdleInWorkingStateEnabled(HKEY_LOCAL_MACHINE, wdfSubKey)) {
            matchedInstanceId = instanceIdBuf;
            break;
        }
    }

    SetupDiDestroyDeviceInfoList(devInfoSet);
    return matchedInstanceId;
}

// 打开对应 USB 蓝牙适配器的设备属性窗口（用户可切至「电源管理」取消勾选节能）；失败时回退到设备管理器。
inline bool OpenBluetoothPowerSavingSettings(
    HWND hwnd,
    const std::wstring& deviceInstanceId,
    HANDLE* outProcessHandle = nullptr) {
    if (outProcessHandle) {
        *outProcessHandle = nullptr;
    }
    if (!deviceInstanceId.empty()) {
        const std::wstring params =
            L"devmgr.dll,DeviceProperties_RunDLL /DeviceID \"" + deviceInstanceId + L"\"";
        SHELLEXECUTEINFOW sei{};
        sei.cbSize = sizeof(sei);
        sei.fMask = SEE_MASK_NOCLOSEPROCESS;
        sei.hwnd = hwnd;
        sei.lpVerb = L"open";
        sei.lpFile = L"rundll32.exe";
        sei.lpParameters = params.c_str();
        sei.nShow = SW_SHOWNORMAL;
        if (ShellExecuteExW(&sei)) {
            if (outProcessHandle) {
                *outProcessHandle = sei.hProcess;
            } else if (sei.hProcess) {
                CloseHandle(sei.hProcess);
            }
            return true;
        }
    }

    const HINSTANCE fallback = ShellExecuteW(
        hwnd,
        L"open",
        L"devmgmt.msc",
        nullptr,
        nullptr,
        SW_SHOWNORMAL);
    return reinterpret_cast<intptr_t>(fallback) > 32;
}

}  // namespace seamless
