#include "../src/autostart_manager.h"
#include "../src/clipboard_writer.h"
#include "../src/config_store.h"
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

    std::cout << "\nUnit tests finished: " << gPassed << " passed, " << gFailed << " failed.\n";
    return gFailed == 0 ? 0 : 1;
}
