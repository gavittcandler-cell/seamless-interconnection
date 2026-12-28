#pragma once

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <cstdint>
#include <functional>
#include <string>

namespace seamless {

struct HotkeyDialogResult {
    bool accepted = false;
    uint32_t modifiers = 0;
    uint32_t vk = 0;
};

// 弹出原生快捷键设置模态窗口：
// - 用户可在录入框直接按下组合键，支持清除快捷键；
// - 点击保存时调用 tryApplyCallback 执行 RegisterHotKey 实时冲突探测；
// - 若回调返回 false，窗口保持打开并显示 outErrorText。
HotkeyDialogResult ShowHotkeySettingsDialog(
    HINSTANCE hInstance,
    HWND ownerHwnd,
    uint32_t currentModifiers,
    uint32_t currentVk,
    const std::function<bool(uint32_t mods, uint32_t vk, std::wstring& outErrorText)>& tryApplyCallback);

}  // namespace seamless
