#include "../src/autostart_manager.h"
#include "../src/bt_power_saving_checker.h"
#include "../src/clipboard_reader.h"
#include "../src/clipboard_writer.h"
#include "../src/config_store.h"
#include "../src/content_validator.h"
#include "../src/frame_reassembler.h"
#include "../src/hotkey_util.h"
#include "../src/media_clipboard.h"
#include "../src/p2p_protocol.h"
#include "../src/pairing_notify_checker.h"
#include "../src/recovery_guard.h"
#include "../src/rolling_logger.h"
#include "../src/single_instance.h"
#include "../src/utf8_util.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

int gPassed = 0;
int gFailed = 0;

void Expect(bool cond, const std::string& expr, const char* file, int line) {
    if (!cond) {
        std::ostringstream oss;
        oss << file << ":" << line << " assertion failed: " << expr;
        throw std::runtime_error(oss.str());
    }
}

#define EXPECT_TRUE(x) Expect((x), #x, __FILE__, __LINE__)
#define EXPECT_FALSE(x) Expect(!(x), "!(" #x ")", __FILE__, __LINE__)
#define EXPECT_EQ(a, b) Expect(((a) == (b)), #a " == " #b, __FILE__, __LINE__)

void RunTest(const char* name, void (*fn)()) {
    try {
        fn();
        ++gPassed;
        std::cout << "[PASS] " << name << "\n";
    } catch (const std::exception& ex) {
        ++gFailed;
        std::cerr << "[FAIL] " << name << " -> " << ex.what() << "\n";
    }
}

std::filesystem::path MakeTempDir(const std::wstring& suffix) {
    const auto base = std::filesystem::temp_directory_path() /
                      (L"seamless_m6_test_" + std::to_wstring(GetCurrentProcessId()) + L"_" + suffix);
    std::error_code ec;
    std::filesystem::remove_all(base, ec);
    std::filesystem::create_directories(base, ec);
    return base;
}

// 1. UTF-8 <-> UTF-16 与通知预览截断测试
void TestUtf8ConversionAndPreview() {
    // 空输入
    EXPECT_TRUE(seamless::Utf8ToWide("").empty());
    EXPECT_TRUE(seamless::Utf8BytesToWide(nullptr, 10).empty());
    EXPECT_TRUE(seamless::WideToUtf8(L"").empty());

    // 中英文 + 换行 + 原样保留前后空格（不篡改）
    const std::string mixed = "  你好, Seamless!\n第二行\t测试  ";
    const std::wstring wide = seamless::Utf8ToWide(mixed);
    EXPECT_EQ(seamless::WideToUtf8(wide), mixed);

    // Emoji（UTF-16 代理对，U+1F680 🚀 = F0 9F 9A 80）
    const std::string rocketUtf8("\xF0\x9F\x9A\x80", 4);
    const std::wstring rocketWide = seamless::Utf8ToWide(rocketUtf8);
    EXPECT_EQ(rocketWide.size(), static_cast<size_t>(2));  // High + Low surrogate
    EXPECT_EQ(seamless::WideToUtf8(rocketWide), rocketUtf8);

    // 非法 UTF-8 字节替换兜底（不崩、不空，产出 U+FFFD）
    const uint8_t badBytes[] = {0x41, 0xFF, 0xFE, 0x42};
    const std::wstring badWide = seamless::Utf8BytesToWide(badBytes, sizeof(badBytes));
    EXPECT_FALSE(badWide.empty());
    EXPECT_EQ(badWide.front(), L'A');
    EXPECT_EQ(badWide.back(), L'B');
    EXPECT_TRUE(badWide.find(L'\uFFFD') != std::wstring::npos);

    // 预览截断：3 个 Emoji 截断到 2 个码点，不会劈开代理对，并追加省略号
    const std::wstring threeRockets = rocketWide + rocketWide + rocketWide;
    const std::wstring preview = seamless::BuildNotificationPreview(threeRockets, 2);
    EXPECT_EQ(preview.size(), static_cast<size_t>(5));  // 2*2 + 1('…')
    EXPECT_EQ(preview.back(), L'\u2026');

    // 换行与制表符在预览中折为空格
    const std::wstring multiline = L"A\nB\tC";
    EXPECT_EQ(seamless::BuildNotificationPreview(multiline, 20), L"A B C");
}

// 2. 剪贴板写入与占锁短时重试测试
class FakeClipboardBackend final : public seamless::IClipboardBackend {
public:
    int failCount = 0;
    uint32_t errorCode = ERROR_ACCESS_DENIED;
    int calls = 0;
    std::wstring lastWritten;

    bool TryWriteUnicodeText(void*, std::wstring_view text, uint32_t& outError) override {
        ++calls;
        if (calls <= failCount) {
            outError = errorCode;
            return false;
        }
        lastWritten.assign(text.begin(), text.end());
        outError = 0;
        return true;
    }
};

void TestClipboardRetrySuccessAndExhaustion() {
    // 场景 A：前 3 次被占锁，第 4 次成功
    {
        FakeClipboardBackend backend;
        backend.failCount = 3;
        std::vector<uint32_t> sleeps;
        seamless::ClipboardWriter writer(
            backend,
            5,
            20,
            [&](uint32_t ms) { sleeps.push_back(ms); });

        const auto res = writer.WriteUnicodeText(nullptr, L"测试剪贴板内容");
        EXPECT_TRUE(res.success);
        EXPECT_EQ(res.attemptsUsed, 4);
        EXPECT_EQ(res.lastError, static_cast<uint32_t>(0));
        EXPECT_EQ(backend.lastWritten, L"测试剪贴板内容");
        EXPECT_EQ(sleeps.size(), static_cast<size_t>(3));
        EXPECT_EQ(sleeps[0], static_cast<uint32_t>(20));
    }

    // 场景 B：连续 5 次全部占锁失败，返回失败并保留最后错误码
    {
        FakeClipboardBackend backend;
        backend.failCount = 10;
        backend.errorCode = ERROR_LOCK_VIOLATION;
        std::vector<uint32_t> sleeps;
        seamless::ClipboardWriter writer(
            backend,
            5,
            15,
            [&](uint32_t ms) { sleeps.push_back(ms); });

        const auto res = writer.WriteUnicodeText(nullptr, L"不会成功");
        EXPECT_FALSE(res.success);
        EXPECT_EQ(res.attemptsUsed, 5);
        EXPECT_EQ(res.lastError, static_cast<uint32_t>(ERROR_LOCK_VIOLATION));
        EXPECT_EQ(sleeps.size(), static_cast<size_t>(4));
    }
}

// 3. 单实例互斥锁防多开测试
void TestSingleInstanceMutex() {
    const std::wstring mutexName =
        L"Local\\SeamlessInterconnection_UnitTest_Mutex_" + std::to_wstring(GetCurrentProcessId());
    {
        seamless::SingleInstanceGuard first(mutexName);
        EXPECT_TRUE(first.Acquired());
        EXPECT_FALSE(first.AlreadyRunning());

        seamless::SingleInstanceGuard second(mutexName);
        EXPECT_FALSE(second.Acquired());
        EXPECT_TRUE(second.AlreadyRunning());
    }
    // 第一个实例释放后，新实例应可重新占有
    seamless::SingleInstanceGuard third(mutexName);
    EXPECT_TRUE(third.Acquired());
    EXPECT_FALSE(third.AlreadyRunning());
}

// 4. 配置文件持久化与默认值测试
void TestConfigStoreLoadAndSave() {
    const auto dir = MakeTempDir(L"config");
    const auto cfgPath = dir / L"config.ini";
    seamless::ConfigStore store(cfgPath);

    // 文件不存在时返回默认开启通知
    EXPECT_TRUE(store.Load().notifyOnClipboard);

    // 关闭通知并落盘后读取一致
    seamless::AppConfig cfg{};
    cfg.notifyOnClipboard = false;
    EXPECT_TRUE(store.Save(cfg));
    EXPECT_FALSE(store.Load().notifyOnClipboard);

    // 重新开启通知并落盘后读取一致
    cfg.notifyOnClipboard = true;
    EXPECT_TRUE(store.Save(cfg));
    EXPECT_TRUE(store.Load().notifyOnClipboard);

    // 损坏/注释内容下安全回退默认值
    {
        std::ofstream out(cfgPath, std::ios::out | std::ios::trunc);
        out << "# comment\nnotify_on_clipboard=garbage_value\n";
    }
    EXPECT_TRUE(store.Load().notifyOnClipboard);

    std::error_code ec;
    std::filesystem::remove_all(dir, ec);
}

// 5. 开机自启动注册表读写测试（使用独立临时子键，不触碰真实 Run 键）
void TestAutostartManagerRegistry() {
    const std::wstring testKey =
        L"Software\\SeamlessInterconnection_UnitTest_" + std::to_wstring(GetCurrentProcessId());
    seamless::AutostartManager mgr(testKey, L"TestApp");

    EXPECT_FALSE(mgr.IsEnabled());

    // 未开启自启时调用 SyncPathIfEnabled 不应擅自开启
    bool updated = true;
    EXPECT_TRUE(mgr.SyncPathIfEnabled(L"D:\\NewDir\\SeamlessWindows.exe", &updated));
    EXPECT_FALSE(updated);
    EXPECT_FALSE(mgr.IsEnabled());

    // 开启自启并写入旧路径
    EXPECT_TRUE(mgr.SetEnabled(true, L"C:\\OldDir\\SeamlessWindows.exe"));
    EXPECT_TRUE(mgr.IsEnabled());
    EXPECT_EQ(mgr.GetRegisteredCommand(), L"\"C:\\OldDir\\SeamlessWindows.exe\"");

    // 路径大小写不同视为同一路径，不重复写注册表
    EXPECT_TRUE(mgr.SyncPathIfEnabled(L"c:\\olddir\\seamlesswindows.exe", &updated));
    EXPECT_FALSE(updated);

    // 移动到新目录后启动自动修正路径
    EXPECT_TRUE(mgr.SyncPathIfEnabled(L"D:\\NewDir\\SeamlessWindows.exe", &updated));
    EXPECT_TRUE(updated);
    EXPECT_EQ(mgr.GetRegisteredCommand(), L"\"D:\\NewDir\\SeamlessWindows.exe\"");

    // 取消自启并验证幂等
    EXPECT_TRUE(mgr.SetEnabled(false, L""));
    EXPECT_FALSE(mgr.IsEnabled());
    EXPECT_TRUE(mgr.SetEnabled(false, L""));

    RegDeleteKeyW(HKEY_CURRENT_USER, testKey.c_str());
}

// 6. 滚动日志轮转测试
void TestRollingLoggerRotation() {
    const auto dir = MakeTempDir(L"log");
    const auto logPath = dir / L"seamless.log";
    seamless::RollingLogger logger(logPath, 200);  // 200 B 触发轮转

    for (int i = 0; i < 6; ++i) {
        logger.Info("log_entry_" + std::to_string(i) + "_0123456789abcdef0123456789abcdef");
    }

    EXPECT_TRUE(std::filesystem::exists(logPath));
    EXPECT_TRUE(std::filesystem::exists(logger.BackupFilePath()));
    EXPECT_TRUE(std::filesystem::file_size(logPath) <= 200);
    EXPECT_TRUE(std::filesystem::file_size(logger.BackupFilePath()) > 0);

    std::error_code ec;
    std::filesystem::remove_all(dir, ec);
}

// 7. Modern Standby 唤醒防抖与服务重建防重入测试
void TestRecoveryGuardDebounceAndReentrancy() {
    seamless::RecoveryGuard guard(1500);

    // 连续两次唤醒消息（t=1000, t=1400）应合并为 t=2900 的单次触发
    EXPECT_EQ(guard.RecordWakeSignal(1000), static_cast<uint64_t>(1500));
    EXPECT_TRUE(guard.HasPendingWake());
    EXPECT_FALSE(guard.ConsumeWakeIfDue(2000));  // 距离 t=1000 才 1000ms

    // 400ms 后收到第二条唤醒消息（如 PBT_APMRESUMESUSPEND），防抖窗口顺延
    guard.RecordWakeSignal(1400);
    EXPECT_FALSE(guard.ConsumeWakeIfDue(2500));  // 距离 t=1400 才 1100ms
    EXPECT_TRUE(guard.ConsumeWakeIfDue(2900));   // 满 1500ms，消费一次
    EXPECT_FALSE(guard.HasPendingWake());
    EXPECT_FALSE(guard.ConsumeWakeIfDue(4000));  // 不可重复消费

    // 重建防重入：在途期间再来两次请求，合并记为待补做 1 次
    EXPECT_TRUE(guard.TryBeginRebuild());
    EXPECT_TRUE(guard.IsRebuildInProgress());
    EXPECT_FALSE(guard.TryBeginRebuild());
    EXPECT_FALSE(guard.TryBeginRebuild());

    // 第一轮结束时应返回 true，提示补跑一轮
    EXPECT_TRUE(guard.FinishRebuild());
    EXPECT_FALSE(guard.IsRebuildInProgress());

    // 补跑开始并结束后，无新请求则返回 false
    EXPECT_TRUE(guard.TryBeginRebuild());
    EXPECT_FALSE(guard.FinishRebuild());
}

// 8. Windows 蓝牙配对通知注册表开关检测测试（使用独立临时子键）
void TestPairingNotificationCheckerRegistry() {
    const std::wstring testKey =
        L"Software\\SeamlessInterconnection_PairingCheck_UnitTest_" + std::to_wstring(GetCurrentProcessId());
    const std::wstring valueName = L"AcceptIncomingRequests";
    RegDeleteKeyW(HKEY_CURRENT_USER, testKey.c_str());

    // 键不存在时视为正常开启
    EXPECT_TRUE(seamless::IsBluetoothPairingNotificationEnabled(testKey, valueName));

    HKEY key = nullptr;
    DWORD disp = 0;
    EXPECT_EQ(
        RegCreateKeyExW(
            HKEY_CURRENT_USER,
            testKey.c_str(),
            0,
            nullptr,
            REG_OPTION_NON_VOLATILE,
            KEY_SET_VALUE,
            nullptr,
            &key,
            &disp),
        ERROR_SUCCESS);

    // 键存在但值不存在时视为正常开启
    EXPECT_TRUE(seamless::IsBluetoothPairingNotificationEnabled(testKey, valueName));

    // 值为 0 时判定为已关闭
    DWORD val = 0;
    EXPECT_EQ(
        RegSetValueExW(key, valueName.c_str(), 0, REG_DWORD, reinterpret_cast<const BYTE*>(&val), sizeof(val)),
        ERROR_SUCCESS);
    EXPECT_FALSE(seamless::IsBluetoothPairingNotificationEnabled(testKey, valueName));

    // 值为 1 时判定为正常开启
    val = 1;
    EXPECT_EQ(
        RegSetValueExW(key, valueName.c_str(), 0, REG_DWORD, reinterpret_cast<const BYTE*>(&val), sizeof(val)),
        ERROR_SUCCESS);
    EXPECT_TRUE(seamless::IsBluetoothPairingNotificationEnabled(testKey, valueName));

    RegCloseKey(key);
    RegDeleteKeyW(HKEY_CURRENT_USER, testKey.c_str());
}

// 9. Windows 蓝牙适配器 WDF 节能断电注册表开关检测测试（使用独立临时子键）
void TestBluetoothPowerSavingCheckerRegistry() {
    const std::wstring testKey =
        L"Software\\SeamlessInterconnection_BtPowerCheck_UnitTest_" + std::to_wstring(GetCurrentProcessId());
    RegDeleteKeyW(HKEY_CURRENT_USER, testKey.c_str());

    // 键不存在时返回 false（缺少该选项时不显示菜单引导）
    EXPECT_FALSE(seamless::IsWdfIdleInWorkingStateEnabled(HKEY_CURRENT_USER, testKey));

    HKEY key = nullptr;
    DWORD disp = 0;
    EXPECT_EQ(
        RegCreateKeyExW(
            HKEY_CURRENT_USER,
            testKey.c_str(),
            0,
            nullptr,
            REG_OPTION_NON_VOLATILE,
            KEY_SET_VALUE,
            nullptr,
            &key,
            &disp),
        ERROR_SUCCESS);

    // 键存在但缺少 IdleInWorkingState 值时返回 false
    EXPECT_FALSE(seamless::IsWdfIdleInWorkingStateEnabled(HKEY_CURRENT_USER, testKey));

    // 值为 0 时判定为已关闭（不显示菜单引导）
    DWORD val = 0;
    EXPECT_EQ(
        RegSetValueExW(
            key,
            seamless::kBtIdleInWorkingStateValue,
            0,
            REG_DWORD,
            reinterpret_cast<const BYTE*>(&val),
            sizeof(val)),
        ERROR_SUCCESS);
    EXPECT_FALSE(seamless::IsWdfIdleInWorkingStateEnabled(HKEY_CURRENT_USER, testKey));

    // 值为 1 时判定为已开启节能断电（显示菜单引导）
    val = 1;
    EXPECT_EQ(
        RegSetValueExW(
            key,
            seamless::kBtIdleInWorkingStateValue,
            0,
            REG_DWORD,
            reinterpret_cast<const BYTE*>(&val),
            sizeof(val)),
        ERROR_SUCCESS);
    EXPECT_TRUE(seamless::IsWdfIdleInWorkingStateEnabled(HKEY_CURRENT_USER, testKey));

    RegCloseKey(key);
    RegDeleteKeyW(HKEY_CURRENT_USER, testKey.c_str());
}

// 9. 分片协议编码、单帧/多帧含中文跨包重组与 16 KB 边界测试
void TestFrameReassemblerValidAndUtf8Boundary() {
    seamless::FrameReassembler reassembler(5000);

    // 9.1 单帧短文本（含中文与 Emoji）
    const std::string shortUtf8 = "Hello 无感互联 🚀";
    const std::vector<uint8_t> shortBytes(shortUtf8.begin(), shortUtf8.end());
    const auto shortFrames = seamless::EncodeMessageFrames(shortBytes, 42, 512);
    EXPECT_EQ(shortFrames.size(), static_cast<size_t>(1));
    const auto rShort = reassembler.FeedFrame(shortFrames[0], 1000);
    EXPECT_TRUE(rShort.status == seamless::FeedStatus::Completed);
    EXPECT_EQ(rShort.msgId, static_cast<uint16_t>(42));
    EXPECT_EQ(rShort.msgType, seamless::kMsgTypeClipboardText);
    EXPECT_EQ(std::string(rShort.payload.begin(), rShort.payload.end()), shortUtf8);
    EXPECT_FALSE(reassembler.HasActiveBuffer());

    // 9.2 强制在默认 MTU=23（单帧 20 B，数据区 12 B）下切分多字节中文，验证跨包 UTF-8 零乱码
    std::string longCn;
    for (int i = 0; i < 60; ++i) {
        longCn += "无感互联跨包中文测试😀";
    }
    const std::vector<uint8_t> longCnBytes(longCn.begin(), longCn.end());
    const auto tinyFrames = seamless::EncodeMessageFrames(longCnBytes, 100, 20);
    EXPECT_TRUE(tinyFrames.size() > 100);
    seamless::FeedResult lastRes;
    for (size_t i = 0; i < tinyFrames.size(); ++i) {
        lastRes = reassembler.FeedFrame(tinyFrames[i], 2000 + static_cast<uint64_t>(i * 10));
        if (i + 1 < tinyFrames.size()) {
            EXPECT_TRUE(lastRes.status == seamless::FeedStatus::InProgress);
        }
    }
    EXPECT_TRUE(lastRes.status == seamless::FeedStatus::Completed);
    EXPECT_EQ(std::string(lastRes.payload.begin(), lastRes.payload.end()), longCn);

    // 9.3 恰好 16 KB (16,384 B) 正常通过；16,385 B 编码拒绝 & 重组溢出拒绝
    std::vector<uint8_t> exact16k(seamless::kMaxMessageBytes, static_cast<uint8_t>('A'));
    const auto frames16k = seamless::EncodeMessageFrames(exact16k, 200, 512);
    EXPECT_EQ(frames16k.size(), static_cast<size_t>(33));  // ceil(16384 / 504) = 33
    for (size_t i = 0; i < frames16k.size(); ++i) {
        lastRes = reassembler.FeedFrame(frames16k[i], 5000 + static_cast<uint64_t>(i));
    }
    EXPECT_TRUE(lastRes.status == seamless::FeedStatus::Completed);
    EXPECT_EQ(lastRes.payload.size(), seamless::kMaxMessageBytes);

    std::vector<uint8_t> over16k(seamless::kMaxMessageBytes + 1, static_cast<uint8_t>('B'));
    EXPECT_TRUE(seamless::EncodeMessageFrames(over16k, 201, 512).empty());

    // 构造伪造的 2 帧总和超过 16 KB 的溢出输入
    std::vector<uint8_t> bigFrame0(seamless::kFrameHeaderSize + 10000, static_cast<uint8_t>('X'));
    bigFrame0[0] = seamless::kProtocolVersion;
    bigFrame0[1] = seamless::kMsgTypeClipboardText;
    bigFrame0[2] = 0x00; bigFrame0[3] = 0x09;  // msgId=9
    bigFrame0[4] = 0x00; bigFrame0[5] = 0x00;  // chunkIndex=0
    bigFrame0[6] = 0x00; bigFrame0[7] = 0x02;  // totalChunks=2
    std::vector<uint8_t> bigFrame1(seamless::kFrameHeaderSize + 7000, static_cast<uint8_t>('Y'));
    bigFrame1[0] = seamless::kProtocolVersion;
    bigFrame1[1] = seamless::kMsgTypeClipboardText;
    bigFrame1[2] = 0x00; bigFrame1[3] = 0x09;
    bigFrame1[4] = 0x00; bigFrame1[5] = 0x01;
    bigFrame1[6] = 0x00; bigFrame1[7] = 0x02;
    EXPECT_TRUE(reassembler.FeedFrame(bigFrame0, 6000).status == seamless::FeedStatus::InProgress);
    EXPECT_TRUE(reassembler.FeedFrame(bigFrame1, 6010).status == seamless::FeedStatus::DroppedOverflow);
    EXPECT_FALSE(reassembler.HasActiveBuffer());
}

// 10. 异常帧丢弃、乱序/错 msgId 隔离、0 帧重置与 5 秒半包超时清理测试
void TestFrameReassemblerErrorAndTimeoutRecovery() {
    seamless::FrameReassembler reassembler(5000);

    // 10.1 非法帧头（短于 8 B、错误版本、totalChunks=0、chunkIndex>=totalChunks、空载荷）
    EXPECT_TRUE(reassembler.FeedFrame({0x01, 0x01, 0x00}, 100).status == seamless::FeedStatus::DroppedInvalid);
    EXPECT_TRUE(reassembler.FeedFrame({0x02, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 'a'}, 100).status ==
                seamless::FeedStatus::DroppedInvalid);
    EXPECT_TRUE(reassembler.FeedFrame({0x01, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 'a'}, 100).status ==
                seamless::FeedStatus::DroppedInvalid);
    EXPECT_TRUE(reassembler.FeedFrame({0x01, 0x01, 0x00, 0x01, 0x00, 0x01, 0x00, 0x01, 'a'}, 100).status ==
                seamless::FeedStatus::DroppedInvalid);
    EXPECT_TRUE(reassembler.FeedFrame({0x01, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01}, 100).status ==
                seamless::FeedStatus::DroppedInvalid);

    // 10.2 乱序帧与不同 msgId 干扰帧不影响当前活跃重组
    const std::string msgA = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";  // 36 B -> 3 frames at 20 B
    const auto framesA = seamless::EncodeMessageFrames(
        std::vector<uint8_t>(msgA.begin(), msgA.end()), 10, 20);
    EXPECT_EQ(framesA.size(), static_cast<size_t>(3));

    const std::string msgB = "NEW_MESSAGE_AFTER_ABORT!";
    const auto framesB = seamless::EncodeMessageFrames(
        std::vector<uint8_t>(msgB.begin(), msgB.end()), 11, 20);
    EXPECT_EQ(framesB.size(), static_cast<size_t>(2));

    EXPECT_TRUE(reassembler.FeedFrame(framesA[0], 1000).status == seamless::FeedStatus::InProgress);
    // 跳过第 1 帧直接来第 2 帧 -> 丢弃且保留缓冲区
    EXPECT_TRUE(reassembler.FeedFrame(framesA[2], 1010).status == seamless::FeedStatus::DroppedMismatch);
    // 不同 msgId 的非首帧 -> 丢弃且保留缓冲区
    EXPECT_TRUE(reassembler.FeedFrame(framesB[1], 1020).status == seamless::FeedStatus::DroppedMismatch);
    // 正确续片仍可正常收齐
    EXPECT_TRUE(reassembler.FeedFrame(framesA[1], 1030).status == seamless::FeedStatus::InProgress);
    const auto doneA = reassembler.FeedFrame(framesA[2], 1040);
    EXPECT_TRUE(doneA.status == seamless::FeedStatus::Completed);
    EXPECT_EQ(std::string(doneA.payload.begin(), doneA.payload.end()), msgA);

    // 10.3 中途收到新消息的 chunkIndex==0 立即重置旧半包并正常收齐新消息
    EXPECT_TRUE(reassembler.FeedFrame(framesA[0], 2000).status == seamless::FeedStatus::InProgress);
    EXPECT_TRUE(reassembler.FeedFrame(framesB[0], 2500).status == seamless::FeedStatus::InProgress);
    // 旧消息 A 的延迟第 1 帧被丢弃
    EXPECT_TRUE(reassembler.FeedFrame(framesA[1], 2510).status == seamless::FeedStatus::DroppedMismatch);
    const auto doneB = reassembler.FeedFrame(framesB[1], 2520);
    EXPECT_TRUE(doneB.status == seamless::FeedStatus::Completed);
    EXPECT_EQ(std::string(doneB.payload.begin(), doneB.payload.end()), msgB);

    // 10.4 超过 5 秒半包超时自动清理
    EXPECT_TRUE(reassembler.FeedFrame(framesA[0], 10000).status == seamless::FeedStatus::InProgress);
    EXPECT_TRUE(reassembler.FeedFrame(framesA[1], 15001).status == seamless::FeedStatus::DroppedMismatch);
    EXPECT_FALSE(reassembler.HasActiveBuffer());

    // 10.5 断线显式 Reset 清空半包
    EXPECT_TRUE(reassembler.FeedFrame(framesA[0], 20000).status == seamless::FeedStatus::InProgress);
    reassembler.Reset();
    EXPECT_FALSE(reassembler.HasActiveBuffer());
    EXPECT_TRUE(reassembler.FeedFrame(framesA[1], 20050).status == seamless::FeedStatus::DroppedMismatch);
}

// 11. 剪贴板读取占锁重试与空/非文本拦截测试
class FakeClipboardReadBackend final : public seamless::IClipboardReadBackend {
public:
    int lockFailCount = 0;
    bool returnEmpty = false;
    uint32_t errorCode = ERROR_ACCESS_DENIED;
    int calls = 0;
    std::wstring textToReturn = L"来自电脑的测试文本";

    seamless::ClipboardReadStatus TryReadUnicodeText(
        void*,
        std::wstring& outText,
        uint32_t& outError) override {
        ++calls;
        if (calls <= lockFailCount) {
            outError = errorCode;
            return seamless::ClipboardReadStatus::LockFailed;
        }
        if (returnEmpty) {
            outError = 0;
            return seamless::ClipboardReadStatus::EmptyOrNonText;
        }
        outText = textToReturn;
        outError = 0;
        return seamless::ClipboardReadStatus::Ok;
    }
};

void TestClipboardReaderRetryAndEmpty() {
    // 场景 A：前 2 次占锁失败，第 3 次读取成功
    {
        FakeClipboardReadBackend backend;
        backend.lockFailCount = 2;
        std::vector<uint32_t> sleeps;
        seamless::ClipboardReader reader(backend, 5, 20, [&](uint32_t ms) { sleeps.push_back(ms); });

        const auto res = reader.ReadUnicodeText(nullptr);
        EXPECT_TRUE(res.status == seamless::ClipboardReadStatus::Ok);
        EXPECT_EQ(res.attemptsUsed, 3);
        EXPECT_EQ(res.text, L"来自电脑的测试文本");
        EXPECT_EQ(sleeps.size(), static_cast<size_t>(2));
    }

    // 场景 B：空/非文本直接返回，不触发重试
    {
        FakeClipboardReadBackend backend;
        backend.returnEmpty = true;
        std::vector<uint32_t> sleeps;
        seamless::ClipboardReader reader(backend, 5, 20, [&](uint32_t ms) { sleeps.push_back(ms); });

        const auto res = reader.ReadUnicodeText(nullptr);
        EXPECT_TRUE(res.status == seamless::ClipboardReadStatus::EmptyOrNonText);
        EXPECT_EQ(res.attemptsUsed, 1);
        EXPECT_TRUE(sleeps.empty());
    }

    // 场景 C：连续占锁耗尽全部重试次数
    {
        FakeClipboardReadBackend backend;
        backend.lockFailCount = 10;
        backend.errorCode = ERROR_LOCK_VIOLATION;
        std::vector<uint32_t> sleeps;
        seamless::ClipboardReader reader(backend, 5, 10, [&](uint32_t ms) { sleeps.push_back(ms); });

        const auto res = reader.ReadUnicodeText(nullptr);
        EXPECT_TRUE(res.status == seamless::ClipboardReadStatus::LockFailed);
        EXPECT_EQ(res.attemptsUsed, 5);
        EXPECT_EQ(res.lastError, static_cast<uint32_t>(ERROR_LOCK_VIOLATION));
        EXPECT_EQ(sleeps.size(), static_cast<size_t>(4));
    }
}

// 12. 快捷键组合校验与格式化测试
void TestHotkeyValidationAndFormat() {
    EXPECT_EQ(seamless::FormatHotkeyDisplay(0, 0), L"未设置");
    EXPECT_EQ(seamless::FormatHotkeyDisplay(MOD_CONTROL | MOD_ALT, 'V'), L"Ctrl+Alt+V");
    EXPECT_EQ(seamless::FormatHotkeyDisplay(MOD_CONTROL | MOD_SHIFT, VK_F8), L"Ctrl+Shift+F8");

    EXPECT_TRUE(seamless::ValidateHotkeyCombination(0, 'V') == seamless::HotkeyValidationError::MissingModifier);
    EXPECT_TRUE(seamless::ValidateHotkeyCombination(MOD_SHIFT, 'A') == seamless::HotkeyValidationError::ShiftOnlyNotAllowed);
    EXPECT_TRUE(seamless::ValidateHotkeyCombination(MOD_SHIFT, VK_F5) == seamless::HotkeyValidationError::None);
    EXPECT_TRUE(seamless::ValidateHotkeyCombination(MOD_CONTROL, 'C') == seamless::HotkeyValidationError::ReservedSystemShortcut);
    EXPECT_TRUE(seamless::ValidateHotkeyCombination(MOD_CONTROL, 'V') == seamless::HotkeyValidationError::ReservedSystemShortcut);
    EXPECT_TRUE(seamless::ValidateHotkeyCombination(MOD_ALT, VK_F4) == seamless::HotkeyValidationError::ReservedSystemShortcut);
    EXPECT_TRUE(seamless::ValidateHotkeyCombination(MOD_CONTROL, VK_CONTROL) == seamless::HotkeyValidationError::InvalidKey);
    EXPECT_TRUE(seamless::ValidateHotkeyCombination(MOD_CONTROL | MOD_ALT, 'V') == seamless::HotkeyValidationError::None);

    // 常见应用内快捷键风险提示（允许保存前二次确认）
    EXPECT_FALSE(seamless::GetCommonAppShortcutWarning(MOD_CONTROL | MOD_SHIFT, 'V').empty());
    EXPECT_FALSE(seamless::GetCommonAppShortcutWarning(MOD_CONTROL, 'F').empty());
    EXPECT_TRUE(seamless::GetCommonAppShortcutWarning(MOD_CONTROL | MOD_ALT, 'V').empty());
}

// 13. 配置文件快捷键持久化测试（默认未设置、保存读取、非法值自动清空）
void TestConfigStoreHotkeyPersistence() {
    const auto dir = MakeTempDir(L"hotkey_cfg");
    const auto cfgPath = dir / L"config.ini";
    seamless::ConfigStore store(cfgPath);

    const auto defCfg = store.Load();
    EXPECT_FALSE(defCfg.HasSendHotkey());
    EXPECT_EQ(defCfg.sendHotkeyModifiers, static_cast<uint32_t>(0));
    EXPECT_EQ(defCfg.sendHotkeyVk, static_cast<uint32_t>(0));

    seamless::AppConfig savedCfg{};
    savedCfg.notifyOnClipboard = false;
    savedCfg.sendHotkeyModifiers = MOD_CONTROL | MOD_ALT;
    savedCfg.sendHotkeyVk = 'V';
    EXPECT_TRUE(store.Save(savedCfg));

    const auto loaded = store.Load();
    EXPECT_FALSE(loaded.notifyOnClipboard);
    EXPECT_TRUE(loaded.HasSendHotkey());
    EXPECT_EQ(loaded.sendHotkeyModifiers, static_cast<uint32_t>(MOD_CONTROL | MOD_ALT));
    EXPECT_EQ(loaded.sendHotkeyVk, static_cast<uint32_t>('V'));

    // 写入非法快捷键（Ctrl+C 保留键）时加载阶段自动清空
    {
        std::ofstream out(cfgPath, std::ios::out | std::ios::trunc);
        out << "[general]\nnotify_on_clipboard=1\nsend_hotkey_modifiers=" << MOD_CONTROL
            << "\nsend_hotkey_vk=" << static_cast<uint32_t>('C') << "\n";
    }
    const auto sanitized = store.Load();
    EXPECT_FALSE(sanitized.HasSendHotkey());

    std::error_code ec;
    std::filesystem::remove_all(dir, ec);
}

// 14. 应用层接收回执帧（msgType = 0x02）编码与解析测试
void TestAckPayloadRoundTrip() {
    const auto payloadOk = seamless::BuildAckPayload(0xABCD, seamless::kAckResultSuccess);
    EXPECT_EQ(payloadOk.size(), seamless::kAckPayloadSize);
    const auto frames = seamless::EncodeMessageFrames(
        payloadOk, 0x0012, 512, seamless::kMsgTypeClipboardAck);
    EXPECT_EQ(frames.size(), static_cast<size_t>(1));
    EXPECT_EQ(frames[0].size(), seamless::kFrameHeaderSize + seamless::kAckPayloadSize);

    seamless::FrameHeader hdr{};
    EXPECT_TRUE(seamless::ParseFrameHeader(frames[0], hdr));
    EXPECT_EQ(hdr.msgType, seamless::kMsgTypeClipboardAck);
    EXPECT_EQ(hdr.msgId, static_cast<uint16_t>(0x0012));
    EXPECT_EQ(hdr.chunkIndex, static_cast<uint16_t>(0));
    EXPECT_EQ(hdr.totalChunks, static_cast<uint16_t>(1));

    std::vector<uint8_t> extracted(
        frames[0].begin() + static_cast<std::ptrdiff_t>(seamless::kFrameHeaderSize),
        frames[0].end());
    seamless::AckPayload parsed{};
    EXPECT_TRUE(seamless::ParseAckPayload(extracted, parsed));
    EXPECT_EQ(parsed.ackedMsgId, static_cast<uint16_t>(0xABCD));
    EXPECT_EQ(parsed.resultCode, seamless::kAckResultSuccess);

    // 长度不对的回执载荷应解析失败
    EXPECT_FALSE(seamless::ParseAckPayload({0x01, 0x02}, parsed));
    EXPECT_FALSE(seamless::ParseAckPayload({0x01, 0x02, 0x00, 0x00}, parsed));
}

// 16. M10 P2P BLE 控制信令与 TCP 握手编解码测试
void TestP2pProtocolRoundTrip() {
    seamless::P2pRequestMessage req{42, 0x01};
    const auto reqBytes = seamless::EncodeP2pRequest(req);
    seamless::P2pRequestMessage parsedReq{};
    EXPECT_TRUE(seamless::DecodeP2pRequest(reqBytes, parsedReq));
    EXPECT_EQ(parsedReq.requestId, static_cast<uint32_t>(42));
    EXPECT_EQ(parsedReq.flags, static_cast<uint8_t>(0x01));

    seamless::P2pReadyMessage ready{};
    ready.sessionId = 0x12345678;
    ready.tcpPort = 45678;
    for (size_t i = 0; i < ready.authToken.size(); ++i) {
        ready.authToken[i] = static_cast<uint8_t>(i + 1);
    }
    ready.ssid = "DIRECT-AB-PC";
    ready.passphrase = "TestPass1234";
    ready.goIps.push_back({192, 168, 137, 1});
    ready.lanIps.push_back({192, 168, 1, 100});

    const auto readyBytes = seamless::EncodeP2pReady(ready);
    // 可直接封装到既有 BLE 8 字节帧头协议中
    const auto bleFrames = seamless::EncodeMessageFrames(
        readyBytes, 0x0021, 512, seamless::kMsgTypeP2pReady);
    EXPECT_EQ(bleFrames.size(), static_cast<size_t>(1));

    seamless::P2pReadyMessage parsedReady{};
    EXPECT_TRUE(seamless::DecodeP2pReady(readyBytes, parsedReady));
    EXPECT_EQ(parsedReady.sessionId, ready.sessionId);
    EXPECT_EQ(parsedReady.tcpPort, ready.tcpPort);
    EXPECT_EQ(parsedReady.ssid, ready.ssid);
    EXPECT_EQ(parsedReady.passphrase, ready.passphrase);
    EXPECT_EQ(parsedReady.goIps.size(), static_cast<size_t>(1));
    EXPECT_EQ(seamless::FormatIpv4(parsedReady.goIps[0]), "192.168.137.1");
    EXPECT_EQ(parsedReady.lanIps.size(), static_cast<size_t>(1));
    EXPECT_EQ(seamless::FormatIpv4(parsedReady.lanIps[0]), "192.168.1.100");

    seamless::P2pHandshake hs{};
    hs.sessionId = ready.sessionId;
    hs.authToken = ready.authToken;
    const auto hsBytes = seamless::EncodeP2pHandshake(hs);
    EXPECT_EQ(hsBytes.size(), seamless::kP2pHandshakeSize);
    seamless::P2pHandshake parsedHs{};
    EXPECT_TRUE(seamless::DecodeP2pHandshake(hsBytes.data(), hsBytes.size(), parsedHs));
    EXPECT_EQ(parsedHs.sessionId, hs.sessionId);
    EXPECT_TRUE(parsedHs.authToken == hs.authToken);

    const auto ackBytes = seamless::EncodeP2pHandshakeAck(0);
    uint16_t status = 99;
    EXPECT_TRUE(seamless::DecodeP2pHandshakeAck(ackBytes.data(), ackBytes.size(), status));
    EXPECT_EQ(status, static_cast<uint16_t>(0));
}

// 17. M10 内容格式校验、自动通道路由与下载目录落盘测试
void TestContentValidationChannelAndDownloads() {
    // 自动通道选择：<= 16 KB 纯文本走 BLE，其余走 P2P
    EXPECT_EQ(
        seamless::SelectTransferChannel(seamless::TransferContentKind::Text, 128),
        seamless::TransferChannel::Ble);
    EXPECT_EQ(
        seamless::SelectTransferChannel(seamless::TransferContentKind::Text, seamless::kMaxMessageBytes),
        seamless::TransferChannel::Ble);
    EXPECT_EQ(
        seamless::SelectTransferChannel(seamless::TransferContentKind::Text, seamless::kMaxMessageBytes + 1),
        seamless::TransferChannel::P2p);
    EXPECT_EQ(
        seamless::SelectTransferChannel(seamless::TransferContentKind::Image, 1024),
        seamless::TransferChannel::P2p);
    EXPECT_EQ(
        seamless::SelectTransferChannel(seamless::TransferContentKind::File, 512),
        seamless::TransferChannel::P2p);

    // PNG 合法与伪造校验
    const std::vector<uint8_t> validPng = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01};
    const auto pngRes = seamless::ValidateTransferContent(
        seamless::TransferContentKind::Image, "image/png", "shot.png", validPng);
    EXPECT_TRUE(pngRes.valid);
    EXPECT_EQ(pngRes.resolvedKind, seamless::TransferContentKind::Image);
    EXPECT_EQ(pngRes.resolvedMime, "image/png");

    const std::vector<uint8_t> fakePng = {'N', 'O', 'T', '_', 'P', 'N', 'G', '!'};
    const auto fakePngRes = seamless::ValidateTransferContent(
        seamless::TransferContentKind::Image, "image/png", "fake.png", fakePng);
    EXPECT_FALSE(fakePngRes.valid);

    // PDF 合法与伪造校验
    const std::vector<uint8_t> validPdf = {'%', 'P', 'D', 'F', '-', '1', '.', '7', '\n'};
    const auto pdfRes = seamless::ValidateTransferContent(
        seamless::TransferContentKind::File, "application/pdf", "..\\..\\report.pdf", validPdf);
    EXPECT_TRUE(pdfRes.valid);
    EXPECT_EQ(pdfRes.resolvedKind, seamless::TransferContentKind::File);
    EXPECT_EQ(pdfRes.sanitizedFileName, "report.pdf");

    const auto badPdfRes = seamless::ValidateTransferContent(
        seamless::TransferContentKind::File, "application/pdf", "bad.pdf", fakePng);
    EXPECT_FALSE(badPdfRes.valid);

    // Word .docx (ZIP PK\x03\x04) 与 .doc (OLE2) 校验
    const std::vector<uint8_t> validDocx = {0x50, 0x4B, 0x03, 0x04, 0x14, 0x00};
    EXPECT_TRUE(seamless::ValidateTransferContent(
        seamless::TransferContentKind::File, "", "spec.docx", validDocx).valid);
    const std::vector<uint8_t> validDoc = {0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1, 0x00};
    EXPECT_TRUE(seamless::ValidateTransferContent(
        seamless::TransferContentKind::File, "", "legacy.doc", validDoc).valid);

    // SHA-256 校验码稳定性
    std::array<uint8_t, seamless::kP2pSha256Size> h1{}, h2{};
    EXPECT_TRUE(seamless::ComputeSha256(validPdf.data(), validPdf.size(), h1));
    EXPECT_TRUE(seamless::ComputeSha256(validPdf.data(), validPdf.size(), h2));
    EXPECT_TRUE(h1 == h2);

    // 下载目录落盘与同名去重测试
    const auto tmpDir = MakeTempDir(L"downloads");
    std::filesystem::path saved1, saved2;
    std::string err;
    EXPECT_TRUE(seamless::SaveBinaryFileToDirectory(tmpDir, "report.pdf", validPdf, saved1, err));
    EXPECT_EQ(saved1.filename().wstring(), L"report.pdf");
    EXPECT_TRUE(seamless::SaveBinaryFileToDirectory(tmpDir, "report.pdf", validPdf, saved2, err));
    EXPECT_EQ(saved2.filename().wstring(), L"report (1).pdf");
    std::error_code ec;
    std::filesystem::remove_all(tmpDir, ec);
}

}  // namespace

int main() {
    RunTest("TestUtf8ConversionAndPreview", TestUtf8ConversionAndPreview);
    RunTest("TestClipboardRetrySuccessAndExhaustion", TestClipboardRetrySuccessAndExhaustion);
    RunTest("TestSingleInstanceMutex", TestSingleInstanceMutex);
    RunTest("TestConfigStoreLoadAndSave", TestConfigStoreLoadAndSave);
    RunTest("TestAutostartManagerRegistry", TestAutostartManagerRegistry);
    RunTest("TestRollingLoggerRotation", TestRollingLoggerRotation);
    RunTest("TestRecoveryGuardDebounceAndReentrancy", TestRecoveryGuardDebounceAndReentrancy);
    RunTest("TestPairingNotificationCheckerRegistry", TestPairingNotificationCheckerRegistry);
    RunTest("TestBluetoothPowerSavingCheckerRegistry", TestBluetoothPowerSavingCheckerRegistry);
    RunTest("TestFrameReassemblerValidAndUtf8Boundary", TestFrameReassemblerValidAndUtf8Boundary);
    RunTest("TestFrameReassemblerErrorAndTimeoutRecovery", TestFrameReassemblerErrorAndTimeoutRecovery);
    RunTest("TestClipboardReaderRetryAndEmpty", TestClipboardReaderRetryAndEmpty);
    RunTest("TestHotkeyValidationAndFormat", TestHotkeyValidationAndFormat);
    RunTest("TestConfigStoreHotkeyPersistence", TestConfigStoreHotkeyPersistence);
    RunTest("TestAckPayloadRoundTrip", TestAckPayloadRoundTrip);
    RunTest("TestP2pProtocolRoundTrip", TestP2pProtocolRoundTrip);
    RunTest("TestContentValidationChannelAndDownloads", TestContentValidationChannelAndDownloads);

    std::cout << "\nUnit tests finished: " << gPassed << " passed, " << gFailed << " failed.\n";
    return gFailed == 0 ? 0 : 1;
}
