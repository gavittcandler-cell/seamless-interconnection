# 无感互联（Seamless Interconnection）

一款基于低功耗蓝牙（BLE）的 Android 与 Windows 跨端无感剪贴板投送工具，无需连接同一局域网、无需打开应用主界面，下拉 Android 快捷设置磁贴即可将手机剪贴板文本投送并写入 Windows 系统剪贴板。

## 1. 效果展示

<table>
  <tr>
    <th align="center">Android 端设备管理</th>
    <th align="center">设备详情与快捷操作</th>
    <th align="center">下拉磁贴无感投送（动图）</th>
  </tr>
  <tr>
    <td align="center"><img src="docs/assets/demo_android_home.png" alt="Android 首页" width="230" /></td>
    <td align="center"><img src="docs/assets/demo_android_detail.png" alt="设备详情抽屉" width="230" /></td>
    <td align="center"><img src="docs/assets/demo_tile_send.gif" alt="下拉磁贴无感投送演示" width="230" /></td>
  </tr>
</table>

## 2. 核心特性

### 2.1 Android 端

- 快捷设置磁贴无感投送：日常操作无需打开应用主界面，下拉快捷设置点击磁贴即可读取最新一条手机剪贴板文本并投送到电脑。
- 后台常驻与自动拉起：采用 `connectedDevice` 类型前台服务维持后台存活，支持开机自启、划卡重建与点击磁贴冷启动，并提供省电策略与自启动权限引导。
- 断线恢复与通道自愈：支持蓝牙开关切换、超距回连与链路异常时的自动重连，点击磁贴时若通道未就绪可自动串行直连并补发。
- 系统级配对加密与多设备管理：复用系统蓝牙配对与加密链路，采用专用 128-bit UUID 扫描发现设备，支持多台已配对电脑后台待机自动回连，并隔离配对中设备与已配对设备的连接通道。

### 2.2 Windows 端

- 轻量无黑窗常驻：采用 C++（C++/WinRT + Win32 API）编译为单文件桌面进程 `SeamlessWindows.exe`，运行于当前用户桌面会话，无控制台窗口、无额外运行时依赖，内置单实例防多开。
- 自动写入系统剪贴板与通知：接收 UTF-8 文本并原样写入 Windows 剪贴板，内置剪贴板占锁短时重试，可选弹出包含内容预览的系统通知。
- 系统托盘管理：常驻任务栏托盘，提供连接状态显示、通知开关、开机自启动开关、重启 BLE 服务、重置电脑蓝牙与查看滚动日志等功能；检测到系统禁用蓝牙配对通知时会在托盘主动提示并引导开启。
- 异常与睡眠唤醒恢复：支持蓝牙未开启时启动等待、蓝牙手动开关及 Modern Standby 睡眠唤醒后自动重建 GATT 服务与广播。

## 3. 运行环境与前置条件

### 3.1 Android 端

- 运行环境：Android 9（API 28）及以上支持 BLE 的手机；推荐 Android 12（API 31）及以上（蓝牙权限与精确定位权限解绑）。
- 权限要求：需授予蓝牙相关权限（附近设备）；后台稳定常驻建议按应用内引导开启自启动并将省电策略设为无限制。
- 构建依赖：JDK 17、Android SDK（`compileSdk` 35）。

### 3.2 Windows 端

- 运行环境：Windows 10 / 11（x64），需配备支持 BLE 外设模式（Peripheral Role）的蓝牙适配器。
- 构建依赖：MSVC Build Tools（支持 C++20）与 Windows 11 SDK。

## 4. 快速开始

### 4.1 构建并运行 Windows 端

1. 确认 `windows\build.bat` 中的 `VCVARS` 路径与本机 MSVC `vcvars64.bat` 路径一致。
2. 在仓库根目录执行构建与单元测试脚本：

```bat
windows\build.bat
```

3. 构建通过后，运行生成的可执行文件：

```bat
windows\build\SeamlessWindows.exe
```

4. 确认任务栏右下角出现系统托盘图标，右键菜单状态显示「等待连接（广播中）」。

### 4.2 构建并安装 Android 端

1. 在 `android` 目录下执行构建命令：

```bat
cd android
gradlew.bat assembleDebug
```

2. 通过 ADB 将安装包安装到手机（或手动传至手机安装）：

```bat
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### 4.3 首次配对与日常使用

1. 打开手机端「无感互联」应用，按提示授予蓝牙权限，点击右上角「+」扫描并连接运行中的 Windows 设备，完成系统蓝牙配对。
2. 按需在应用设置页完成后台保活（省电策略与自启动）引导，并将「投送剪贴板」快捷磁贴添加到手机下拉控制中心。
3. 日常使用时，在手机任意应用中复制文本后，下拉控制中心点击「投送剪贴板」磁贴，文本将自动写入 Windows 系统剪贴板。

## 5. 开源协议

本项目采用 MIT + NO CLAUDE License（MITNC-1.0，`LicenseRef-MITNC-1.0`）许可协议，完整条款见 [LICENSE](LICENSE)。
