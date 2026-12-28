#pragma once

#include <cstdint>
#include <string>

namespace seamless {

enum class HotkeyValidationError {
    None,
    MissingModifier,
    ShiftOnlyNotAllowed,
    InvalidKey,
    ReservedSystemShortcut,
};

// 过滤仅保留合法的 Win32 修饰键位（MOD_ALT | MOD_CONTROL | MOD_SHIFT | MOD_WIN）
uint32_t NormalizeHotkeyModifiers(uint32_t modifiers);

// 判断虚拟键码是否为纯修饰键（Ctrl/Alt/Shift/Win）
bool IsModifierOnlyVk(uint32_t vk);

// 判断虚拟键码是否为支持作为全局快捷键主键的按键
bool IsSupportedHotkeyVk(uint32_t vk);

// 校验组合键是否合法（要求至少包含 Ctrl/Alt/Win 之一，且不能为高频系统编辑快捷键）
HotkeyValidationError ValidateHotkeyCombination(uint32_t modifiers, uint32_t vk);

// 返回面向用户的校验错误说明
std::wstring DescribeHotkeyValidationError(HotkeyValidationError err);

// 若组合键与常见软件的应用内快捷键（如 Ctrl+Shift+V 无格式粘贴、Ctrl+F 查找等）重合，
// 返回用途说明供界面风险提示与二次确认；无重合返回空字符串。
std::wstring GetCommonAppShortcutWarning(uint32_t modifiers, uint32_t vk);

// 格式化为人类可读的快捷键字符串（如 L"Ctrl+Alt+V"）；未设置返回 L"未设置"
std::wstring FormatHotkeyDisplay(uint32_t modifiers, uint32_t vk);

}  // namespace seamless
