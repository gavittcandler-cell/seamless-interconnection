#include "hotkey_util.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

namespace seamless {

namespace {

constexpr uint32_t kAllowedModifierMask = MOD_ALT | MOD_CONTROL | MOD_SHIFT | MOD_WIN;

std::wstring FormatVirtualKeyName(uint32_t vk) {
    if (vk >= 'A' && vk <= 'Z') {
        return std::wstring(1, static_cast<wchar_t>(vk));
    }
    if (vk >= '0' && vk <= '9') {
        return std::wstring(1, static_cast<wchar_t>(vk));
    }
    if (vk >= VK_F1 && vk <= VK_F12) {
        return L"F" + std::to_wstring(vk - VK_F1 + 1);
    }
    switch (vk) {
        case VK_SPACE: return L"Space";
        case VK_INSERT: return L"Insert";
        case VK_DELETE: return L"Delete";
        case VK_HOME: return L"Home";
        case VK_END: return L"End";
        case VK_PRIOR: return L"PageUp";
        case VK_NEXT: return L"PageDown";
        case VK_UP: return L"Up";
        case VK_DOWN: return L"Down";
        case VK_LEFT: return L"Left";
        case VK_RIGHT: return L"Right";
        case VK_OEM_3: return L"`";
        case VK_OEM_MINUS: return L"-";
        case VK_OEM_PLUS: return L"=";
        case VK_OEM_4: return L"[";
        case VK_OEM_6: return L"]";
        case VK_OEM_5: return L"\\";
        case VK_OEM_1: return L";";
        case VK_OEM_7: return L"'";
        case VK_OEM_COMMA: return L",";
        case VK_OEM_PERIOD: return L".";
        case VK_OEM_2: return L"/";
        default: {
            const UINT scanCode = MapVirtualKeyW(vk, MAPVK_VK_TO_VSC);
            if (scanCode != 0) {
                wchar_t buf[32]{};
                if (GetKeyNameTextW(static_cast<LONG>(scanCode << 16), buf, ARRAYSIZE(buf)) > 0) {
                    return std::wstring(buf);
                }
            }
            return L"VK_" + std::to_wstring(vk);
        }
    }
}

}  // namespace

uint32_t NormalizeHotkeyModifiers(uint32_t modifiers) {
    return modifiers & kAllowedModifierMask;
}

bool IsModifierOnlyVk(uint32_t vk) {
    switch (vk) {
        case VK_SHIFT:
        case VK_LSHIFT:
        case VK_RSHIFT:
        case VK_CONTROL:
        case VK_LCONTROL:
        case VK_RCONTROL:
        case VK_MENU:
        case VK_LMENU:
        case VK_RMENU:
        case VK_LWIN:
        case VK_RWIN:
            return true;
        default:
            return false;
    }
}

bool IsSupportedHotkeyVk(uint32_t vk) {
    if (IsModifierOnlyVk(vk)) {
        return false;
    }
    if ((vk >= 'A' && vk <= 'Z') || (vk >= '0' && vk <= '9')) {
        return true;
    }
    if (vk >= VK_F1 && vk <= VK_F12) {
        return true;
    }
    switch (vk) {
        case VK_SPACE:
        case VK_INSERT:
        case VK_DELETE:
        case VK_HOME:
        case VK_END:
        case VK_PRIOR:
        case VK_NEXT:
        case VK_UP:
        case VK_DOWN:
        case VK_LEFT:
        case VK_RIGHT:
        case VK_OEM_1:
        case VK_OEM_2:
        case VK_OEM_3:
        case VK_OEM_4:
        case VK_OEM_5:
        case VK_OEM_6:
        case VK_OEM_7:
        case VK_OEM_PLUS:
        case VK_OEM_COMMA:
        case VK_OEM_MINUS:
        case VK_OEM_PERIOD:
            return true;
        default:
            return false;
    }
}

HotkeyValidationError ValidateHotkeyCombination(uint32_t modifiers, uint32_t vk) {
    const uint32_t mods = NormalizeHotkeyModifiers(modifiers);
    if (!IsSupportedHotkeyVk(vk)) {
        return HotkeyValidationError::InvalidKey;
    }
    if (mods == 0) {
        return HotkeyValidationError::MissingModifier;
    }
    // 禁止仅 Shift 搭配普通字符/数字键，避免干扰正常输入
    if (mods == MOD_SHIFT && !(vk >= VK_F1 && vk <= VK_F12)) {
        return HotkeyValidationError::ShiftOnlyNotAllowed;
    }
    // 拦截高频系统/编辑快捷键
    if (mods == MOD_CONTROL &&
        (vk == 'C' || vk == 'V' || vk == 'X' || vk == 'Z' || vk == 'A' || vk == 'S')) {
        return HotkeyValidationError::ReservedSystemShortcut;
    }
    if (mods == MOD_ALT && vk == VK_F4) {
        return HotkeyValidationError::ReservedSystemShortcut;
    }
    return HotkeyValidationError::None;
}

std::wstring DescribeHotkeyValidationError(HotkeyValidationError err) {
    switch (err) {
        case HotkeyValidationError::None:
            return L"";
        case HotkeyValidationError::MissingModifier:
            return L"请至少搭配一个修饰键（Ctrl、Alt、Shift 或 Win）。";
        case HotkeyValidationError::ShiftOnlyNotAllowed:
            return L"为避免影响日常输入，请不要仅使用 Shift 搭配普通按键，请搭配 Ctrl、Alt 或 Win。";
        case HotkeyValidationError::InvalidKey:
            return L"不支持该按键，请使用字母、数字、F1～F12 或常用符号键。";
        case HotkeyValidationError::ReservedSystemShortcut:
            return L"该组合键属于常用系统或编辑快捷键，请更换其他组合键。";
        default:
            return L"快捷键组合无效。";
    }
}

std::wstring GetCommonAppShortcutWarning(uint32_t modifiers, uint32_t vk) {
    const uint32_t mods = NormalizeHotkeyModifiers(modifiers);
    if (mods == (MOD_CONTROL | MOD_SHIFT)) {
        switch (vk) {
            case 'V': return L"常用于浏览器/编辑器的无格式粘贴或终端粘贴";
            case 'C': return L"常用于终端复制或开发者工具快捷键";
            case 'Z': return L"常用于编辑器重做（Redo）";
            case 'T': return L"常用于浏览器恢复已关闭标签页";
            case 'N': return L"常用于新建无痕窗口或新建文件夹";
            case 'W': return L"常用于关闭整个浏览器/编辑器窗口";
            case 'P': return L"常用于编辑器命令面板（如 VS Code）";
            default: break;
        }
    }
    if (mods == MOD_CONTROL) {
        switch (vk) {
            case 'F': return L"常用于软件内查找";
            case 'H': return L"常用于查找替换或浏览历史";
            case 'W': return L"常用于关闭当前标签页";
            case 'T': return L"常用于新建标签页";
            case 'N': return L"常用于新建窗口或文档";
            case 'R': return L"常用于刷新页面";
            case 'P': return L"常用于打印或快速打开文件";
            case 'O': return L"常用于打开文件";
            case 'Y': return L"常用于重做（Redo）";
            default: break;
        }
    }
    return L"";
}

std::wstring FormatHotkeyDisplay(uint32_t modifiers, uint32_t vk) {
    const uint32_t mods = NormalizeHotkeyModifiers(modifiers);
    if (mods == 0 || vk == 0) {
        return L"未设置";
    }
    std::wstring out;
    if ((mods & MOD_CONTROL) != 0) out += L"Ctrl+";
    if ((mods & MOD_ALT) != 0) out += L"Alt+";
    if ((mods & MOD_SHIFT) != 0) out += L"Shift+";
    if ((mods & MOD_WIN) != 0) out += L"Win+";
    out += FormatVirtualKeyName(vk);
    return out;
}

}  // namespace seamless
