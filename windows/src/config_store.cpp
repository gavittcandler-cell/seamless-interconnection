#include "config_store.h"
#include "hotkey_util.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <shlobj.h>

#include <algorithm>
#include <cctype>
#include <fstream>
#include <sstream>
#include <string>

namespace seamless {

namespace {

std::string Trim(std::string s) {
    auto isSpace = [](unsigned char c) { return std::isspace(c) != 0; };
    s.erase(s.begin(), std::find_if(s.begin(), s.end(), [&](unsigned char c) { return !isSpace(c); }));
    s.erase(std::find_if(s.rbegin(), s.rend(), [&](unsigned char c) { return !isSpace(c); }).base(), s.end());
    return s;
}

std::string ToLower(std::string s) {
    std::transform(s.begin(), s.end(), s.begin(), [](unsigned char c) {
        return static_cast<char>(std::tolower(c));
    });
    return s;
}

}  // namespace

ConfigStore::ConfigStore(std::filesystem::path filePath)
    : filePath_(std::move(filePath)) {}

AppConfig ConfigStore::Load() const {
    AppConfig cfg{};
    std::ifstream in(filePath_, std::ios::in);
    if (!in.is_open()) {
        return cfg;
    }

    std::string line;
    while (std::getline(in, line)) {
        line = Trim(line);
        if (line.empty() || line[0] == '#' || line[0] == ';' || line[0] == '[') {
            continue;
        }
        const auto eq = line.find('=');
        if (eq == std::string::npos) {
            continue;
        }
        const std::string key = ToLower(Trim(line.substr(0, eq)));
        const std::string val = ToLower(Trim(line.substr(eq + 1)));
        if (key == "notify_on_clipboard") {
            if (val == "0" || val == "false" || val == "no" || val == "off") {
                cfg.notifyOnClipboard = false;
            } else if (val == "1" || val == "true" || val == "yes" || val == "on") {
                cfg.notifyOnClipboard = true;
            }
        } else if (key == "send_hotkey_modifiers") {
            try {
                const unsigned long parsed = std::stoul(val);
                cfg.sendHotkeyModifiers = NormalizeHotkeyModifiers(static_cast<uint32_t>(parsed));
            } catch (...) {
                cfg.sendHotkeyModifiers = 0;
            }
        } else if (key == "send_hotkey_vk") {
            try {
                const unsigned long parsed = std::stoul(val);
                cfg.sendHotkeyVk = static_cast<uint32_t>(parsed);
            } catch (...) {
                cfg.sendHotkeyVk = 0;
            }
        }
    }
    if (cfg.sendHotkeyModifiers != 0 || cfg.sendHotkeyVk != 0) {
        if (ValidateHotkeyCombination(cfg.sendHotkeyModifiers, cfg.sendHotkeyVk) != HotkeyValidationError::None) {
            cfg.sendHotkeyModifiers = 0;
            cfg.sendHotkeyVk = 0;
        }
    }
    return cfg;
}

bool ConfigStore::Save(const AppConfig& config) const {
    std::error_code ec;
    if (filePath_.has_parent_path()) {
        std::filesystem::create_directories(filePath_.parent_path(), ec);
    }

    const auto tempPath = filePath_.wstring() + L".tmp";
    {
        std::ofstream out(std::filesystem::path(tempPath), std::ios::out | std::ios::trunc);
        if (!out.is_open()) {
            return false;
        }
        out << "[general]\n";
        out << "notify_on_clipboard=" << (config.notifyOnClipboard ? "1" : "0") << "\n";
        out << "send_hotkey_modifiers=" << config.sendHotkeyModifiers << "\n";
        out << "send_hotkey_vk=" << config.sendHotkeyVk << "\n";
        out.flush();
        if (!out.good()) {
            return false;
        }
    }

    std::filesystem::rename(std::filesystem::path(tempPath), filePath_, ec);
    if (ec) {
        // Windows rename 目标存在时可能失败，改用 MoveFileExW 原子覆盖
        if (!MoveFileExW(tempPath.c_str(), filePath_.c_str(), MOVEFILE_REPLACE_EXISTING)) {
            std::filesystem::remove(std::filesystem::path(tempPath), ec);
            return false;
        }
    }
    return true;
}

std::filesystem::path GetDefaultAppDataDir() {
    PWSTR rawPath = nullptr;
    std::filesystem::path dir;
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &rawPath)) && rawPath != nullptr) {
        dir = std::filesystem::path(rawPath) / L"SeamlessInterconnection";
        CoTaskMemFree(rawPath);
    } else {
        dir = std::filesystem::temp_directory_path() / L"SeamlessInterconnection";
    }
    std::error_code ec;
    std::filesystem::create_directories(dir, ec);
    return dir;
}

}  // namespace seamless
