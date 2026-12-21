# 006 Windows 端常驻服务与断线恢复方案

> 对应里程碑：M6（已完成；实测记录：[M6_Windows端常驻服务与写入剪贴板.md](../worklogs/M6_Windows端常驻服务与写入剪贴板.md)）
> 关联代码与测试：[windows/src/](../../windows/src/)、[unit_tests.cpp](../../windows/tests/unit_tests.cpp)、[build.bat](../../windows/build.bat)
> 平台原理：[03_Windows_Platform.md](../mental_model/03_Windows_Platform.md)
> Android 端对应机制：[005-断线恢复方案.md](005-断线恢复方案.md)

## 1. 目标
使用 Windows 用户态后台桌面进程替代命令行验证脚本，实现无控制台窗口常驻、开机自启动、收到手机文本后稳定写入系统剪贴板，并在蓝牙开关或睡眠唤醒后自动恢复 BLE 服务与广播。

## 2. 解决方案

### 2.1 进程运行形态与本地存储
- 语言与产物：采用 C++（C++/WinRT + Win32 API），通过 MSVC Build Tools 与 Windows 11 SDK 编译为单个无控制台窗口的可执行文件（`SeamlessWindows.exe`），不依赖 Python 或 .NET 运行时。
- 运行会话：运行于当前登录用户的桌面会话，避开 Session 0 隔离，正常读写用户剪贴板与展示系统托盘。
- 单实例约束：进程启动时创建全局命名互斥锁（`CreateMutexW`），若已有实例运行则直接退出，防止多进程重复注册 `0xFFF0` 服务或争抢剪贴板。
- 配置与日志：统一保存在 `%LOCALAPPDATA%\SeamlessInterconnection\`（配置文件 `config.ini`、日志文件 `seamless.log`）；日志文件超过 2 MB 自动轮转并保留 1 份备份（`seamless.log.1`），防止长期运行占用过多磁盘。

### 2.2 系统托盘与右键菜单
进程常驻任务栏右下角系统托盘，右键菜单固定包含以下 7 项：

| 菜单项 | 类型 | 行为说明 |
|---|---|---|
| 状态行 | 只读文本 | 显示当前状态，如「已连接：Redmi K70 Ultra」「等待连接（广播中）」「蓝牙未开启」「正在重建服务...」 |
| 收到剪贴板时弹通知 | 勾选开关 | 默认开启；写入剪贴板成功后弹出右下角系统通知（使用 `Shell_NotifyIcon`，单可执行文件无需安装快捷方式即可生效），状态持久化到本地配置文件 |
| 开机自启动 | 勾选开关 | 读写当前用户注册表 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`，不需要管理员权限 |
| 重启 BLE 服务 | 点击动作 | 停止广播 → 销毁并重建 `0xFFF0` / `0xFFF1` GATT 服务 → 重新开启广播，不开关电脑蓝牙总开关 |
| 重置电脑蓝牙 | 点击动作 | 手动触发：通过 WinRT `Radio` 关闭电脑蓝牙 2 秒 → 重新开启 → 重建 GATT 服务与广播，用于处理驱动层无响应 |
| 打开日志 | 点击动作 | 调用系统默认编辑器打开本地滚动日志文件 |
| 退出 | 点击动作 | 停止广播、释放 GATT 服务、移除托盘图标并退出进程 |

### 2.3 BLE GATT 服务与剪贴板写入
- GATT 服务配置（与 Android 端保持一致）：
  - Service UUID：`0xFFF0`（`0000fff0-0000-1000-8000-00805f9b34fb`）
  - Characteristic UUID：`0xFFF1`（`0000fff1-0000-1000-8000-00805f9b34fb`）
  - 特征属性：`Read | Write | WriteWithoutResponse | Notify`
  - 保护级别：`GattProtectionLevel::EncryptionRequired`（复用系统级蓝牙配对加密）
  - 广播参数：`IsConnectable = true`、`IsDiscoverable = true`
- 连接状态跟踪：通过 `SubscribedClientsChanged` 与已配对/已连接 BLE 设备监听，同步更新托盘状态行与悬停提示。
- 剪贴板写入：在 `WriteRequested` 回调中读取字节流，按 UTF-8 原样解码为 UTF-16 宽字符，不增删空格或截断；写入操作投递至主窗口线程串行执行，避免并发访问；遇到剪贴板被其他程序占用导致 `OpenClipboard` 失败时，执行短时重试（最多 5 次、间隔 20 ms）。
- 写入响应与通知：写入成功后返回 GATT 写入响应；若「收到剪贴板时弹通知」处于开启状态，弹出包含文本前 40 字预览及字节数的系统通知。

### 2.4 蓝牙异常与睡眠唤醒恢复
- 启动时蓝牙未开启：进程不退出，托盘状态显示「蓝牙未开启」，等待蓝牙开启后自动注册 `0xFFF0` 服务并启动广播。
- 用户手动开关蓝牙：监听 WinRT `Radio::StateChanged`；蓝牙关闭时释放旧 `GattServiceProvider` 并更新状态，重新开启后延迟 500 ms 自动重建服务与广播。
- Modern Standby 睡眠唤醒：隐藏窗口监听 Windows 电源消息（`WM_POWERBROADCAST` 中的 `PBT_APMRESUMEAUTOMATIC` / `PBT_APMRESUMESUSPEND`），防抖 1.5 秒后执行停广播、销毁旧 `GattServiceProvider`、重建服务与重开广播；若唤醒期间物理链路已断，由 Android 端 `autoConnect=true` 自动回连；若链路未断，重建服务会触发 Android 端 `onServiceChanged()` 自动刷新订阅。
- 蓝牙总开关约束：任何异常或唤醒场景下均不自动开关电脑蓝牙总开关，避免中断已连接的蓝牙耳机、鼠标或键盘；遇到驱动层无响应时，由用户通过托盘右键「重置电脑蓝牙」手动恢复。
