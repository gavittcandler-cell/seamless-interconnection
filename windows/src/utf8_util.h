#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>

namespace seamless {

// 将 UTF-8 字节流解码为 UTF-16 宽字符串；遇到非法 UTF-8 字节序列时以 U+FFFD 替换，不抛异常也不截断。
std::wstring Utf8BytesToWide(const uint8_t* data, size_t size);
std::wstring Utf8ToWide(std::string_view utf8);

// 将 UTF-16 宽字符串编码为 UTF-8（供日志与配置文件落盘使用）。
std::string WideToUtf8(std::wstring_view wide);

// 按 Unicode 码点安全截断用于通知展示的预览文本（避免从 UTF-16 代理对中间切断 Emoji），
// 同时将换行/制表符折成空格便于单行展示。
std::wstring BuildNotificationPreview(std::wstring_view wide, size_t maxCodePoints = 40);

}  // namespace seamless
