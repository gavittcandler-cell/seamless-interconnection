#include "single_instance.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

namespace seamless {

SingleInstanceGuard::SingleInstanceGuard(const std::wstring& mutexName) {
    HANDLE h = CreateMutexW(nullptr, FALSE, mutexName.c_str());
    if (h == nullptr) {
        acquired_ = false;
        alreadyRunning_ = (GetLastError() == ERROR_ACCESS_DENIED);
        return;
    }
    if (GetLastError() == ERROR_ALREADY_EXISTS) {
        CloseHandle(h);
        handle_ = nullptr;
        acquired_ = false;
        alreadyRunning_ = true;
        return;
    }
    handle_ = h;
    acquired_ = true;
    alreadyRunning_ = false;
}

SingleInstanceGuard::~SingleInstanceGuard() {
    if (handle_ != nullptr) {
        CloseHandle(static_cast<HANDLE>(handle_));
        handle_ = nullptr;
    }
}

}  // namespace seamless
