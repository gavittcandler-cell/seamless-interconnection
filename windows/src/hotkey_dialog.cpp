#include "hotkey_dialog.h"
#include "hotkey_util.h"

#include <algorithm>

namespace seamless {

namespace {

constexpr const wchar_t* kHotkeyDialogClass = L"SeamlessHotkeySettingsDialog";
constexpr const wchar_t* kHotkeyCaptureClass = L"SeamlessHotkeyCaptureBox";

constexpr int IDC_CAPTURE_BOX = 3001;
constexpr int IDC_STATUS_LABEL = 3002;
constexpr int IDC_BTN_SAVE = 3003;
constexpr int IDC_BTN_CLEAR = 3004;
constexpr int IDC_BTN_CANCEL = 3005;

int ScaleDpi(int px, UINT dpi) {
    return MulDiv(px, static_cast<int>(dpi), 96);
}

uint32_t QueryCurrentModifiers() {
    uint32_t mods = 0;
    if ((GetKeyState(VK_CONTROL) & 0x8000) != 0) mods |= MOD_CONTROL;
    if ((GetKeyState(VK_MENU) & 0x8000) != 0) mods |= MOD_ALT;
    if ((GetKeyState(VK_SHIFT) & 0x8000) != 0) mods |= MOD_SHIFT;
    if ((GetKeyState(VK_LWIN) & 0x8000) != 0 || (GetKeyState(VK_RWIN) & 0x8000) != 0) mods |= MOD_WIN;
    return mods;
}

struct HotkeyDialogState {
    uint32_t pendingModifiers = 0;
    uint32_t pendingVk = 0;
    bool accepted = false;
    bool closed = false;
    HFONT uiFont = nullptr;
    HFONT keyFont = nullptr;
    HBRUSH bgBrush = nullptr;
    COLORREF statusColor = RGB(96, 106, 120);
    HWND hwndDialog = nullptr;
    HWND hwndCapture = nullptr;
    HWND hwndStatus = nullptr;
    std::function<bool(uint32_t, uint32_t, std::wstring&)> tryApply;

    void UpdateCaptureDisplay() const {
        if (hwndCapture) {
            InvalidateRect(hwndCapture, nullptr, TRUE);
        }
    }

    void SetStatusText(const std::wstring& text, COLORREF color = RGB(96, 106, 120)) {
        statusColor = color;
        if (hwndStatus) {
            SetWindowTextW(hwndStatus, text.c_str());
            InvalidateRect(hwndStatus, nullptr, TRUE);
        }
    }
};

LRESULT CALLBACK CaptureBoxWndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    auto* state = reinterpret_cast<HotkeyDialogState*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
        case WM_GETDLGCODE:
            return DLGC_WANTALLKEYS;

        case WM_LBUTTONDOWN:
            SetFocus(hwnd);
            InvalidateRect(hwnd, nullptr, TRUE);
            return 0;

        case WM_SETFOCUS:
        case WM_KILLFOCUS:
            InvalidateRect(hwnd, nullptr, TRUE);
            return 0;

        case WM_KEYDOWN:
        case WM_SYSKEYDOWN: {
            if (!state) return 0;
            const uint32_t vk = static_cast<uint32_t>(wParam);
            if (vk == VK_ESCAPE) {
                PostMessageW(state->hwndDialog, WM_COMMAND, IDC_BTN_CANCEL, 0);
                return 0;
            }
            if (vk == VK_BACK || vk == VK_DELETE) {
                const uint32_t mods = QueryCurrentModifiers();
                if (mods == 0) {
                    state->pendingModifiers = 0;
                    state->pendingVk = 0;
                    state->UpdateCaptureDisplay();
                    state->SetStatusText(L"已清空快捷键，点击「保存」生效。");
                    return 0;
                }
            }
            if (IsModifierOnlyVk(vk)) {
                return 0;
            }
            const uint32_t mods = QueryCurrentModifiers();
            const auto err = ValidateHotkeyCombination(mods, vk);
            if (err != HotkeyValidationError::None) {
                state->SetStatusText(DescribeHotkeyValidationError(err), RGB(200, 48, 48));
                return 0;
            }
            state->pendingModifiers = mods;
            state->pendingVk = vk;
            state->UpdateCaptureDisplay();
            const std::wstring appWarn = GetCommonAppShortcutWarning(mods, vk);
            if (!appWarn.empty()) {
                state->SetStatusText(
                    L"提示：" + FormatHotkeyDisplay(mods, vk) + L" " + appWarn +
                        L"，设为全局快捷键会覆盖软件内功能。",
                    RGB(184, 102, 0));
            } else {
                state->SetStatusText(L"已录入组合键，点击「保存」时将检测全局快捷键冲突。");
            }
            return 0;
        }

        case WM_PAINT: {
            PAINTSTRUCT ps{};
            HDC hdc = BeginPaint(hwnd, &ps);
            RECT rc{};
            GetClientRect(hwnd, &rc);

            const bool focused = (GetFocus() == hwnd);
            HBRUSH bgBrush = CreateSolidBrush(focused ? RGB(244, 248, 255) : RGB(255, 255, 255));
            FillRect(hdc, &rc, bgBrush);
            DeleteObject(bgBrush);

            HPEN borderPen = CreatePen(
                PS_SOLID, focused ? 2 : 1, focused ? RGB(46, 124, 246) : RGB(180, 188, 200));
            HGDIOBJ oldPen = SelectObject(hdc, borderPen);
            HGDIOBJ oldBrush = SelectObject(hdc, GetStockObject(NULL_BRUSH));
            Rectangle(hdc, rc.left, rc.top, rc.right, rc.bottom);
            SelectObject(hdc, oldBrush);
            SelectObject(hdc, oldPen);
            DeleteObject(borderPen);

            std::wstring text = L"点击此处并按下组合键";
            if (state && state->pendingModifiers != 0 && state->pendingVk != 0) {
                text = FormatHotkeyDisplay(state->pendingModifiers, state->pendingVk);
            }
            SetBkMode(hdc, TRANSPARENT);
            SetTextColor(
                hdc,
                (state && state->pendingModifiers != 0 && state->pendingVk != 0)
                    ? RGB(24, 32, 48)
                    : RGB(120, 130, 145));
            HGDIOBJ oldFont = nullptr;
            if (state && state->keyFont) {
                oldFont = SelectObject(hdc, state->keyFont);
            }
            DrawTextW(hdc, text.c_str(), -1, &rc, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
            if (oldFont) {
                SelectObject(hdc, oldFont);
            }
            EndPaint(hwnd, &ps);
            return 0;
        }

        default:
            return DefWindowProcW(hwnd, msg, wParam, lParam);
    }
}

LRESULT CALLBACK DialogWndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    auto* state = reinterpret_cast<HotkeyDialogState*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
        case WM_NCCREATE: {
            auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
            state = static_cast<HotkeyDialogState*>(cs->lpCreateParams);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(state));
            if (state) {
                state->hwndDialog = hwnd;
            }
            return TRUE;
        }

        case WM_CTLCOLORSTATIC: {
            if (state && state->bgBrush) {
                HDC hdc = reinterpret_cast<HDC>(wParam);
                HWND ctrl = reinterpret_cast<HWND>(lParam);
                SetBkMode(hdc, TRANSPARENT);
                if (ctrl == state->hwndStatus) {
                    SetTextColor(hdc, state->statusColor);
                } else {
                    SetTextColor(hdc, RGB(32, 38, 48));
                }
                return reinterpret_cast<INT_PTR>(state->bgBrush);
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        case WM_COMMAND: {
            if (!state) return 0;
            const int id = LOWORD(wParam);
            if (id == IDC_BTN_CLEAR) {
                state->pendingModifiers = 0;
                state->pendingVk = 0;
                state->UpdateCaptureDisplay();
                state->SetStatusText(L"已清空快捷键，点击「保存」将关闭快捷键触发。");
                SetFocus(state->hwndCapture);
                return 0;
            }
            if (id == IDC_BTN_SAVE) {
                if (state->pendingModifiers != 0 || state->pendingVk != 0) {
                    const auto err = ValidateHotkeyCombination(state->pendingModifiers, state->pendingVk);
                    if (err != HotkeyValidationError::None) {
                        state->SetStatusText(DescribeHotkeyValidationError(err), RGB(200, 48, 48));
                        SetFocus(state->hwndCapture);
                        return 0;
                    }
                    const std::wstring appWarn =
                        GetCommonAppShortcutWarning(state->pendingModifiers, state->pendingVk);
                    if (!appWarn.empty()) {
                        const std::wstring label =
                            FormatHotkeyDisplay(state->pendingModifiers, state->pendingVk);
                        const std::wstring prompt =
                            label + L" " + appWarn + L"。\n\n"
                            L"将其设为全局快捷键后，其他软件中的该快捷键将被覆盖，是否仍要保存？";
                        const int choice = MessageBoxW(
                            hwnd,
                            prompt.c_str(),
                            L"快捷键可能与常用软件冲突",
                            MB_YESNO | MB_ICONWARNING | MB_DEFBUTTON2);
                        if (choice != IDYES) {
                            SetFocus(state->hwndCapture);
                            return 0;
                        }
                    }
                }
                std::wstring applyErr;
                if (state->tryApply && !state->tryApply(state->pendingModifiers, state->pendingVk, applyErr)) {
                    state->SetStatusText(
                        applyErr.empty() ? L"该快捷键已被系统或其他程序占用，请更换组合键。" : applyErr,
                        RGB(200, 48, 48));
                    SetFocus(state->hwndCapture);
                    return 0;
                }
                state->accepted = true;
                state->closed = true;
                DestroyWindow(hwnd);
                return 0;
            }
            if (id == IDC_BTN_CANCEL) {
                state->accepted = false;
                state->closed = true;
                DestroyWindow(hwnd);
                return 0;
            }
            return 0;
        }

        case WM_CLOSE:
            if (state) {
                state->accepted = false;
                state->closed = true;
            }
            DestroyWindow(hwnd);
            return 0;

        default:
            return DefWindowProcW(hwnd, msg, wParam, lParam);
    }
}

void EnsureDialogClassesRegistered(HINSTANCE hInstance) {
    WNDCLASSEXW wc{};
    wc.cbSize = sizeof(WNDCLASSEXW);
    wc.lpfnWndProc = &DialogWndProc;
    wc.hInstance = hInstance;
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    wc.hbrBackground = reinterpret_cast<HBRUSH>(COLOR_WINDOW + 1);
    wc.lpszClassName = kHotkeyDialogClass;
    RegisterClassExW(&wc);

    WNDCLASSEXW cc{};
    cc.cbSize = sizeof(WNDCLASSEXW);
    cc.lpfnWndProc = &CaptureBoxWndProc;
    cc.hInstance = hInstance;
    cc.hCursor = LoadCursorW(nullptr, IDC_IBEAM);
    cc.hbrBackground = reinterpret_cast<HBRUSH>(COLOR_WINDOW + 1);
    cc.lpszClassName = kHotkeyCaptureClass;
    RegisterClassExW(&cc);
}

}  // namespace

HotkeyDialogResult ShowHotkeySettingsDialog(
    HINSTANCE hInstance,
    HWND ownerHwnd,
    uint32_t currentModifiers,
    uint32_t currentVk,
    const std::function<bool(uint32_t mods, uint32_t vk, std::wstring& outErrorText)>& tryApplyCallback) {
    EnsureDialogClassesRegistered(hInstance);

    HotkeyDialogState state;
    state.pendingModifiers = currentModifiers;
    state.pendingVk = currentVk;
    state.tryApply = tryApplyCallback;

    const UINT dpi = ownerHwnd ? GetDpiForWindow(ownerHwnd) : 96;
    const int dlgW = ScaleDpi(472, dpi);
    const int dlgH = ScaleDpi(252, dpi);

    RECT workArea{};
    SystemParametersInfoW(SPI_GETWORKAREA, 0, &workArea, 0);
    const int posX = workArea.left + ((workArea.right - workArea.left) - dlgW) / 2;
    const int posY = workArea.top + ((workArea.bottom - workArea.top) - dlgH) / 2;

    state.bgBrush = CreateSolidBrush(RGB(255, 255, 255));

    HWND hwnd = CreateWindowExW(
        WS_EX_DLGMODALFRAME | WS_EX_TOPMOST,
        kHotkeyDialogClass,
        L"设置投送剪贴板快捷键",
        WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU,
        posX,
        posY,
        dlgW,
        dlgH,
        ownerHwnd,
        nullptr,
        hInstance,
        &state);
    if (!hwnd) {
        if (state.bgBrush) DeleteObject(state.bgBrush);
        return {};
    }

    state.uiFont = CreateFontW(
        -ScaleDpi(14, dpi), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
        DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY,
        DEFAULT_PITCH | FF_SWISS, L"Microsoft YaHei UI");
    state.keyFont = CreateFontW(
        -ScaleDpi(17, dpi), 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE,
        DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY,
        DEFAULT_PITCH | FF_SWISS, L"Microsoft YaHei UI");

    RECT clientRc{};
    GetClientRect(hwnd, &clientRc);
    const int clientW = clientRc.right - clientRc.left;
    const int margin = ScaleDpi(20, dpi);
    const int contentW = clientW - margin * 2;

    HWND hTip = CreateWindowExW(
        0, L"STATIC",
        L"点击下方输入框并按下组合键（需包含 Ctrl、Alt 或 Win）：",
        WS_CHILD | WS_VISIBLE | SS_LEFT,
        margin, ScaleDpi(16, dpi), contentW, ScaleDpi(24, dpi),
        hwnd, nullptr, hInstance, nullptr);

    state.hwndCapture = CreateWindowExW(
        0, kHotkeyCaptureClass, L"",
        WS_CHILD | WS_VISIBLE | WS_TABSTOP,
        margin, ScaleDpi(46, dpi), contentW, ScaleDpi(44, dpi),
        hwnd, reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_CAPTURE_BOX)), hInstance, nullptr);
    SetWindowLongPtrW(state.hwndCapture, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(&state));

    std::wstring initialHint;
    if (currentModifiers != 0 && currentVk != 0) {
        const std::wstring appWarn = GetCommonAppShortcutWarning(currentModifiers, currentVk);
        if (!appWarn.empty()) {
            initialHint = L"当前生效：" + FormatHotkeyDisplay(currentModifiers, currentVk) +
                          L"（提示：" + appWarn + L"）";
            state.statusColor = RGB(184, 102, 0);
        } else {
            initialHint = L"当前生效：" + FormatHotkeyDisplay(currentModifiers, currentVk) +
                          L"（可直接重新按键覆盖）";
        }
    } else {
        initialHint = L"当前未设置快捷键。录入后点击「保存」将实时检测全局冲突。";
    }
    state.hwndStatus = CreateWindowExW(
        0, L"STATIC",
        initialHint.c_str(),
        WS_CHILD | WS_VISIBLE | SS_LEFT,
        margin, ScaleDpi(100, dpi), contentW, ScaleDpi(44, dpi),
        hwnd, reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_STATUS_LABEL)), hInstance, nullptr);

    const int btnY = ScaleDpi(156, dpi);
    const int btnH = ScaleDpi(32, dpi);
    const int btnW = ScaleDpi(88, dpi);
    const int clearW = ScaleDpi(104, dpi);
    const int gap = ScaleDpi(10, dpi);

    HWND hClear = CreateWindowExW(
        0, L"BUTTON", L"清除快捷键",
        WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON,
        margin, btnY, clearW, btnH,
        hwnd, reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_BTN_CLEAR)), hInstance, nullptr);

    HWND hCancel = CreateWindowExW(
        0, L"BUTTON", L"取消",
        WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON,
        margin + contentW - btnW, btnY, btnW, btnH,
        hwnd, reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_BTN_CANCEL)), hInstance, nullptr);

    HWND hSave = CreateWindowExW(
        0, L"BUTTON", L"保存",
        WS_CHILD | WS_VISIBLE | BS_DEFPUSHBUTTON,
        margin + contentW - btnW * 2 - gap, btnY, btnW, btnH,
        hwnd, reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_BTN_SAVE)), hInstance, nullptr);

    if (state.uiFont) {
        SendMessageW(hTip, WM_SETFONT, reinterpret_cast<WPARAM>(state.uiFont), TRUE);
        SendMessageW(state.hwndStatus, WM_SETFONT, reinterpret_cast<WPARAM>(state.uiFont), TRUE);
        SendMessageW(hClear, WM_SETFONT, reinterpret_cast<WPARAM>(state.uiFont), TRUE);
        SendMessageW(hSave, WM_SETFONT, reinterpret_cast<WPARAM>(state.uiFont), TRUE);
        SendMessageW(hCancel, WM_SETFONT, reinterpret_cast<WPARAM>(state.uiFont), TRUE);
    }

    ShowWindow(hwnd, SW_SHOW);
    SetForegroundWindow(hwnd);
    SetFocus(state.hwndCapture);

    MSG msg{};
    while (!state.closed && GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }

    if (state.uiFont) DeleteObject(state.uiFont);
    if (state.keyFont) DeleteObject(state.keyFont);
    if (state.bgBrush) DeleteObject(state.bgBrush);

    HotkeyDialogResult result;
    result.accepted = state.accepted;
    result.modifiers = state.pendingModifiers;
    result.vk = state.pendingVk;
    return result;
}

}  // namespace seamless
