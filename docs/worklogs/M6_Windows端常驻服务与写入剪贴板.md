背景：在 M4/M5 联调过程中提前复现了 Windows 端 BLE 协议栈假死与重配异常，针对 Windows 蓝牙在长期运行及开关重置后的稳定性进行排查与对照实验，作为 M6 阶段的前置记录。

日期：2026-12-14 ~ 2026-12-17

---

## 里程碑定义（M6：Windows 端常驻服务、自启动与写入剪贴板）

- **目的**：用 Windows 用户态后台桌面进程替代命令行验证脚本，实现无黑窗常驻、开机自动就绪、收到手机文本稳定写入剪贴板，并在蓝牙开关或睡眠唤醒后自动恢复 BLE 服务与广播。
- **定位**：让电脑端具备日常常驻可用性，与 Android 端（M3~M5）组成完整的单向无感剪贴板投送链路。
- **方案**：[006-Windows端常驻与恢复方案.md](../decisions/006-Windows端常驻与恢复方案.md)
- **任务内容**：使用 C++（C++/WinRT + Win32）编译单文件无黑窗可执行程序（`SeamlessWindows.exe`）；实现单实例互斥防多开与右下角系统托盘（含状态行、通知开关、开机自启、重启 BLE 服务、重置电脑蓝牙、打开日志、退出共 7 项菜单）；复现 `0xFFF0`/`0xFFF1` 加密 GATT 服务端并将收到的 UTF-8 文本原样写入剪贴板（含占锁短时重试与可开关系统通知）；监听蓝牙状态与 Modern Standby 睡眠唤醒消息，自动重建 GATT 服务和重启广播，不自动开关电脑蓝牙；接入滚动日志与本地单元测试。
- **范围**：只负责 Windows 端用户态常驻、单次写入剪贴板、开机自启与睡眠唤醒恢复；不做 >512 B 多片帧头重组（归属 M7），不做电脑 → 手机反向投送，不做自动开关电脑蓝牙总开关。
- **验收**：
  1. [x] 单 exe 无黑窗运行、防多开生效、托盘 7 项菜单功能正常，本地单元测试全部通过（`7/7` 通过；`SeamlessWindows.exe` 433.5 KB）
  2. [x] Redmi K70 Ultra 磁贴投送中英文剪贴板后，Windows 原样写入剪贴板并按开关触发通知（中英文 28 B / 37 B 实测一致）
  3. [x] 蓝牙关闭态启动等待恢复、托盘「重启 BLE 服务」与「重置电脑蓝牙」后，手机能自动恢复连接（实测均自动回连并投送成功）
  4. [x] 实际睡眠唤醒后 GATT 服务与广播自动恢复（真实待机唤醒实测通过，2 秒回连并投送成功）；开机自启注册表写入/删除与路径自动修正已测通，实际重启暂不测试，待后续自然重启观察

---

## 一、测试环境与工程配置
- **Windows 侧**：台式主机（Windows 11）+ 绿联 Ugreen Bluetooth 5.4 Adapter（Realtek 方案，`USB\VID_0BDA&PID_B851&MI_00`），使用 MSVC 14.50 + Windows 11 SDK `10.0.26100.0`（`/std:c++20 /W4 /utf-8`）新增独立工程 `windows/`（构建脚本 [build.bat](../../windows/build.bat)）：
  编译生成单文件无黑窗用户态常驻程序 `windows/build/SeamlessWindows.exe`（**433.5 KB**，私有内存约 **10.3 MB**，无外部运行库依赖）；包含 `utf8_util`、`config_store`、`rolling_logger`、`single_instance`、`autostart_manager`、`clipboard_writer`、`recovery_guard`、`ble_gatt_server`、`tray_app`、`main` 共 10 个模块，配置与滚动日志存放于 `%LOCALAPPDATA%\SeamlessInterconnection\`。
- **Android 侧**：Redmi K70 Ultra（`MBW4H6J7MNSOB6FM`，Android 15 / API 35 / HyperOS `OS2.0.210.0.VNNCNXM`），运行已完成 M5 的自研应用。

---

## 二、前置排查：Windows BLE 协议栈稳定性实验（2026-12-14）

配置：
Windows 侧：台式主机 + 绿联 Ugreen Bluetooth 5.4 Adapter（Realtek 方案，USB\VID_0BDA&PID_B851&MI_00），运行 M1/M2 联调脚本（ENCRYPTION_REQUIRED 保护级别，注册 0xFFF0 / 0xFFF1 服务并开启 BLE 广播）。主机自 2026-10-09 开机后已连续运行 66 天，当日多次进出 Modern Standby 待机/唤醒会话。
Android 侧：Redmi K70 Ultra（Android 15 / HyperOS），自研应用已开启前台保活服务，系统蓝牙栈已挂起对电脑的 autoConnect=true 自动回连登记。

问题发现：

问题一：
启动 Windows 侧 BLE 广播脚本后，手机自动回连能够建立 BLE 物理链路，但电脑端脚本始终无建连/订阅回调，手机端每隔 30 秒触发一次本地超时断连（status=22）并不断循环重连。
环境：Windows 蓝牙适配器驱动状态为 OK，bthserv / BTAGService / DeviceAssociationService 三个系统服务均正常运行，BTHUSB 系统事件日志无报错；手机下挂的全部 BLE GATT 服务子节点均处于 Unknown 状态。

查证：
手机端底层蓝牙协议栈日志：手机物理建连后，协议栈率先发出了读 GATT 数据库哈希请求（read_db_hash），随后30.003 秒未收到 Windows 侧任何 ATT 回复，触发 30 秒 ATT 事务超时并主动断开链路，重复上述建连断连循环
Windows端脚本：当 Windows 蓝牙协议栈把某台 BLE 设备的系统连接状态置为 `CONNECTED` 时，系统向脚本回调 `watcher.added`，脚本打印 `[BLE 已建连]`。出错时间段未有打印

分析：Windows侧不进行ATT回复，且系统未修改BLE连接状态，归因为蓝牙协议栈问题。结合机器持续运行66天，归因概率更大

验证：使用传统方法，重启蓝牙/机器。重启蓝牙之后，不再出现ATT超时循环，脚本正常打印 `[BLE 已建连]`

问题二：
在上述问题背景下，开关 Windows 蓝牙并恢复BLE连接后，手机收到 Windows 侧发起的重新配对请求；因仅在手机端点击确认、电脑端未同步确认 6 位配对码，触发 SMP 对端响应超时（reason 81），导致手机侧清除了本地对该电脑的绑定记录。
环境：双端此前已完成配对，出现问题一的无ATT回复之后，Windows侧系统蓝牙重启，并在设备树中保留 Redmi K70 Ultra 记录。

实验：

1. 清理 Windows 侧残留的 Redmi K70 Ultra 旧配对记录，双端重新完成一次配对，确认恢复 MTU=517 B 与 Notify 订阅。
2. 对照实验：在正常已配对状态下，再次通过 WinRT 关闭 Windows 蓝牙 3 秒后重新开启，并重启电脑端脚本。结果：双端配对记录完好保留，全程零配对弹窗，4 秒内手机免确认自动回连并完成 MTU=517 B、服务发现与 Notify 订阅全链路恢复；同时观察到电脑脚本重启重新注册 GATT 服务时，手机侧自动收到了 onServiceChanged() 回调。

分析：
开关Windows系统蓝牙触发重新配对，属于Windows BLE协议栈异常所致，双端密钥失步的偶发现象。



结论与后续：
1. Windows 端在长期运行或多次睡眠/待机唤醒后，存在 BLE 协议栈 ATT 层假死风险，M6 设计 Windows 常驻服务时需重点验证睡眠唤醒后的 GATT 服务与广播自动恢复，必要时考虑异常自检与重置策略。
2. 正常配对状态下，开关 Windows 蓝牙或重启电脑不会丢失绑定，手机端可免确认自动恢复至通道就绪。
3. 电脑端重启 GATT 服务会触发 Android 侧 `onServiceChanged()` 回调，已在 [M5_断线恢复与通道自愈.md](M5_断线恢复与通道自愈.md) 中实现并真机验证通过（不断开物理链路即可自动刷新服务发现与订阅）。

---

## 三、实施与验证过程

### 1. WinRT 启动广播瞬态 `Aborted` 导致状态误报与重复启动报错
- **发现的问题**：首次启动 `SeamlessWindows.exe` 时，日志输出 `0xFFF0 / 0xFFF1 已就绪，广播状态=Aborted`，800ms 后自动恢复分支又报 `0x8000000e（在意外的时间调用了方法）`。
- **问题定位**：核对时间戳（`11:51:05.719` → `11:51:05.732`）发现，调用 `GattServiceProvider::StartAdvertising()` 后 Windows 会在约 12ms 内先经过瞬态 `Aborted` 再自动切为 `Started`。初版调用后立即读状态撞上了瞬态 `Aborted`，且恢复分支在等 800ms 前查状态、等完未复查，导致对着已 `Started` 的广播重复调用 `StartAdvertising()`。
- **修复方式**：调用 `StartAdvertising()` 后等待 150ms 稳态再读状态；监听 `AdvertisementStatusChanged(Started)` 同步更新托盘状态；广播恢复分支改为先等 800ms 再复查状态，若已 `Started` 则直接退出。
- **验证结果**：✅ 通过。重启、蓝牙开关与睡眠唤醒复测均零警告，稳定进入 `广播状态=Started`。

### 2. 新版托盘悬停不显示应用名与状态
- **发现的问题**：鼠标悬停在右下角系统托盘图标上无任何文字提示。
- **问题定位**：[tray_app.cpp](../../windows/src/tray_app.cpp) 启用了 `NOTIFYICON_VERSION_4`，按微软规范该版本默认关闭系统自带悬停提示，仅设 `NIF_TIP` 不会显示 `szTip`。
- **修复方式**：在 `AddTrayIcon()` 与 `UpdateTrayIconAndTooltip()` 的 `uFlags` 中补齐 `NIF_SHOWTIP`。
- **验证结果**：✅ 通过。悬停可正常显示 `无感互联 - 已连接：Redmi K70 Ultra` / `无感互联 - 等待连接（广播中）`。

### 3. 移动 `.exe` 目录后开机自启路径未同步
- **发现的问题**：`AutostartManager::IsEnabled()` 原先只判断注册表项是否存在，移动 `.exe` 到新目录后再启动，右键菜单仍显示已勾选但注册表仍指向旧路径。
- **修复方式**：在 [autostart_manager.cpp](../../windows/src/autostart_manager.cpp) 新增 `SyncPathIfEnabled()`，并将获取当前程序路径改为 `QueryFullProcessImageNameW`；启动时若已开启自启且路径变更，自动把注册表更新为当前 `.exe` 路径并写日志。
- **验证结果**：✅ 通过。已在 `TestAutostartManagerRegistry` 中覆盖未开启不擅自开启、同路径大小写不重写、换目录自动更新 3 种场景。

### 4. 本地单元测试验证（[unit_tests.cpp](../../windows/tests/unit_tests.cpp)）
- 编写独立 C++ 测试程序 `windows/build/SeamlessTests.exe`，覆盖 7 组核心逻辑：
  - `TestUtf8ConversionAndPreview`（中英文/换行/前后空格原样转换、Emoji UTF-16 代理对、非法字节 `U+FFFD` 替换、按码点截断预览）；
  - `TestClipboardRetrySuccessAndExhaustion`（占锁前 3 次失败第 4 次成功、5 次耗尽返回错误码）；
  - `TestSingleInstanceMutex`（命名互斥锁防多开与释放后重占）；
  - `TestConfigStoreLoadAndSave`（默认开启通知、开关读写与异常值回退）；
  - `TestAutostartManagerRegistry`（独立临时注册表子键开关、路径自动更新与幂等删除）；
  - `TestRollingLoggerRotation`（超上限自动轮转 `.1` 备份）；
  - `TestRecoveryGuardDebounceAndReentrancy`（1500ms 唤醒防抖合并与重建防重入补跑）。
- **验证结果**：✅ 通过（`7 passed, 0 failed`）。

### 5. 防多开、托盘菜单与 K70 磁贴投送写剪贴板联测
- **防多开单实例**：已运行实例时再次启动第二个 `SeamlessWindows.exe`，第二个进程立即退出（`exitCode=0`），进程数保持 1。
- **托盘菜单与配置持久化**：右键 7 项菜单显示正常；通知开关读写 `%LOCALAPPDATA%\SeamlessInterconnection\config.ini`、开机自启读写 `HKCU\...\Run\SeamlessInterconnection`、退出菜单（114ms 停广播安全退出）均正常。
- **K70 磁贴投送英文与中文**：
  - `14:36:45.763`：K70 磁贴投送英文 `M6_CPP_CLIP_TEST_20261217_OK`（28 B），Windows `Get-Clipboard` 读回原样一致（1 次写入成功）；
  - `14:37:56.935`：K70 磁贴投送中文 `你好无感互联M6中文测试_2026`（37 B），Windows `Get-Clipboard` 读回原样一致（1 次写入成功）；
  - `14:37:16.138`：关闭托盘通知开关后再次投送（`14:37:18.079`），剪贴板仍正常写入且不弹通知，重新开启后恢复。
- **验证结果**：✅ 通过。

### 6. 蓝牙关闭启动、重启服务、重置蓝牙与真实睡眠唤醒验证
- **蓝牙关闭态启动 → 开蓝牙恢复**：`14:39:34.089` 电脑蓝牙关闭时启动 `SeamlessWindows.exe`，进程存活等待；`14:39:49.506` 打开蓝牙，500ms 后重建 `0xFFF0`/`0xFFF1` 广播，K70 于 `14:39:51.844` 自动回连至 `MTU=517 B`，随后 `14:39:57.198` 投送 37 B 中文剪贴板成功。
- **托盘「重启 BLE 服务」**：`14:38:24.360` 触发重建，29ms 重开广播（未碰蓝牙总开关）；K70 不断物理链路收到 `onServiceChanged()`，410ms 内恢复 `已连接：Redmi K70 Ultra | MTU=517 B`，随后 `14:38:29.062` 投送 37 B 中文成功。
- **托盘「重置电脑蓝牙」**：`14:38:46.616` 触发关蓝牙 2 秒 → 重开 → `14:38:49.987` 重建广播；K70 走 `autoConnect=true` 于 `14:38:54.645` 自动回连至 `MTU=517 B`，随后 `14:38:56.210` 投送 37 B 中文成功。
- **真实睡眠/现代待机唤醒**：`14:42:47.709` 收到 `PBT_APMSUSPEND` 进入待机；`14:43:02.864` / `14:43:02.930` 唤醒间隔 66ms 连续收到 `PBT_APMRESUMEAUTOMATIC` 与 `PBT_APMRESUMESUSPEND`，防抖合并于 `14:43:04.449`（+1519ms）执行单次重建，50ms 内恢复广播（未碰蓝牙总开关）；`14:43:06.703`（约 2 秒）K70 自动回连至 `MTU=517 B`；`14:43:26.236` 投送 37 B 中文剪贴板 1 次写入成功。
- **验证结果**：✅ 通过。

### 7. M10 版本长时物理断链后 BLE 无法自动回连
- 发现的问题：切换至 M10 版本后，多次超过 2 分钟的手机物理断链均无法自动回连。断链后 Windows 端日志显示已执行停播再重开且 WinRT 返回 `Started`，同进程内点击「重启蓝牙接收服务」重建 `GattServiceProvider` 后等待 30 秒仍无建连回调，仅 2 分钟以内的短断链可自动恢复。
- 系统层面排查与修正：核查对应时段无系统睡眠或现代待机记录，蓝牙适配器本体 `USB\VID_0BDA&PID_B851&MI_00\6&14814B67&0&0000` 的 `WDF\IdleInWorkingState` 已为 `0`、`MSPower_DeviceEnable` 为 `False`。随后在系统层面进一步禁用平衡电源方案交直流下的 USB 选择性暂停，并将上游 USB 根集线器的 `MSPower_DeviceEnable` 设为 `False`，但修改生效后 M10 长时断链无法自动回连的问题仍原样复现，未得到解决。
- 版本回退对照：将 Windows 端回退至 M9 构建版本验证。在 M10 进程断链卡死 26 分钟且未触发任何 P2P 流程的状态下，直接退出 M10 进程并在不重置电脑蓝牙的前提下启动 M9，手机在 1.8 秒内恢复连接，随后 5 分钟与 27 分钟的断链均正常自动回连；期间手机端始终运行同一 M10 APK。回顾全量日志，2026-12-24 关闭适配器节能后至 2026-12-28 上午运行 M9 期间的 17 次断链也全部自动回连，确认 M9 无上述问题。
- 当前状态：静态比对显示 M9 与 M10 在 [ble_gatt_server.cpp](../../windows/src/ble_gatt_server.cpp) 的建链、断链与重播路径无代码差异，M10 引入回连失效的实际归因 `[待实测]`，后续需通过 Windows 原生协议栈抓包等动态手段进一步定位。

---

## 四、关键技术结论与遗留观察项
1. **用户态桌面进程避开 Session 0 隔离可行**：采用 C++（C++/WinRT + Win32）编译无黑窗单 exe（433.5 KB，私有内存约 10.3 MB），无需 Python/.NET 运行时即可稳定读写剪贴板、展示托盘与接收系统电源消息。
2. **STA 主窗口线程 + MTA 独立 BLE 工作线程分离**：Win32 托盘、剪贴板与 `RegisterSuspendResumeNotification` 跑在主窗口线程（STA），WinRT 异步蓝牙建连、重建与 Radio 控制串行跑在独立工作线程（MTA），避免 STA 阻塞死锁与多线程重建竞态。
3. **WinRT 广播存在启动瞬态 `Aborted`**：启动广播后需等待稳态，广播恢复分支需延迟后二次复查状态，避免在状态已变 `Started` 时重复启动报错。
4. 遗留观察项：实际重启电脑后的开机自启动，注册表写入、删除及路径变更自动修正均已验证，暂不单独重启，留待后续自然重启观察。
