背景：对自研应用的数据传输能力、系统蓝牙配对后免确认重连和超距回连进行验证。作为无感、互联互传的基础。

日期：2026-11-26

---

## 里程碑定义（M1：Android 最小 App 发送固定文本）

- **目的**：验证自研 Android 应用具备 BLE 双向文本通信能力，验证系统级蓝牙配对后支持免确认重连，验证超距断连后的自动回连能力。
- **定位**：作为“互传”与“无感”的基础能力，同时验证。
- **任务内容**：Android 侧开发应用，保证在前台时，能够完成和 Windows 侧的文本内容互传显示；具备蓝牙配对功能，并在首次配对后无需再确认重连；测试超距断连后，靠近可无感回连，并具备文本互传能力。
- **范围**：仅限前台界面交互；不含剪贴板读取、快捷磁贴与后台保活。
- **验收**：首次配对，正常拉起系统配对弹窗并完成绑定；双方互发文本，检验结果是否正确送达；断连重连时免二次配对确认；拉远距离断连后，接近一定范围能够恢复连接。
- **待办**：
  1. [x] 应用开发
  2. [x] 首次配对
  3. [x] 文本互发
  4. [x] 手动断连免确认重连测试
  5. [x] 超距断连自动回连测试

---

## 一、测试环境与工程配置
- **Windows 侧**：台式主机 + 绿联 Ugreen Bluetooth 5.4 Adapter（`USB\VID_0BDA&PID_B851&MI_00`，Realtek 方案），运行独立拆分的 M1 验证脚本 `poc/m1_pairing/ble_m1_pairing_verify.py`（`0xFFF0` / `0xFFF1`，开启 `GattProtectionLevel.ENCRYPTION_REQUIRED` 保护级别与断连广播保活）。
- **Android 侧**：Redmi K70 Ultra（`MBW4H6J7MNSOB6FM`），自研最小前台验证应用 `android/`（Kotlin，`minSdk=28`、`compileSdk=35`、`targetSdk=35`，仅含前台界面交互，不含剪贴板读取、快捷磁贴与后台保活）。
  - 核心模块：`BleConstants.kt`（协议常量）、`BleClientManager.kt`（BLE 扫描、系统配对、GATT 通道与自动回连）、`MainActivity.kt`（UI 表现层与权限管理）。

---

## 二、实施与验证过程（对照 M1 验收项）

### 1. 应用开发与首次构建
- 搭建 `android/` Gradle 工程（AGP 8.7.3 / Kotlin 2.0.21 / Gradle 8.10.2 / JDK 17），编译产出 Debug APK 并通过 ADB 安装至 K70。
- **小插曲 1**：首次通过 ADB 安装时，MIUI/HyperOS 因「USB 安装」限制及锁屏状态返回 `INSTALL_FAILED_USER_RESTRICTED`；解锁并开启「USB 安装」后顺利安装成功。

### 2. 首次系统级蓝牙配对（SMP Bonding）
- **遇到的问题**：初版代码在扫描发现 `QH-11193980D1` 后直接调用 `device.createBond()`，0.46 秒即从 `BONDING` 退回 `BOND_NONE`。抓取手机 `logcat` 定位到底层原因为 `btm_acl_disconnected: reason=62 (HCI_ERR_CONN_FAILED_ESTABLISHMENT)`（刚停扫描即裸调 `createBond()` 导致底层 LE 建连建立失败，SMP 同步中止）。
- **修复方式**：将配对时机改为「停扫描后短延迟 200ms → 先通过 `connectGatt(..., TRANSPORT_LE)` 建立稳定的 BLE 链路并完成 MTU 协商与 GATT 服务发现 → 在已稳定链路上调用 `createBond()` 触发系统配对 → 监听到 `BOND_BONDED` 后自动继续写入 `0x2902` CCCD 开启 Notify 订阅」。
- **验证结果**：✅ 通过。成功拉起手机与 Windows 双端系统配对弹窗（Numeric Comparison，6 位配对码 `012239`），双端确认后于 26.5 秒内完成绑定（`NONE -> BONDING -> BONDED`），自动完成 Notify 订阅进入「已就绪（可双向收发）」。

### 3. 双向 UTF-8 文本互发
- **手机 → 电脑**：点击「发送文本」发送 47 B 中英文混合文本 `Hello from Android M1! 你好，无感互联！`，Windows 终端准确解码接收，无乱码、无截断（协商 `MTU = 517 B`）。
- **电脑 → 手机**：Windows 终端发送 72 B 中英文混合文本 `Hello from Windows M1! 收到Android消息，反向推送验证通过！`，Android App 前台日志区实时回调显示无乱码。
- **验证结果**：✅ 通过。

### 4. 手动断连免确认重连测试
- 在 App 点击「断开连接」主动断连（`15:42:49.349`），随后点击「重连已配对」（`15:42:51.699`）。
- **验证结果**：✅ 通过。全程**零配对弹窗**，耗时 **1.90 秒**（`15:42:53.596`）自动恢复 `MTU = 517 B` 与 `0xFFF1` Notify 订阅，Windows 端直接识别设备名 `Redmi K70 Ultra`，重连后再次发送 47 B 文本成功。

### 5. 超距断连自动回连测试（Auto-Reconnect）
- **实现方案**：采用 `autoConnect = true`（系统底层过滤名单被动等待）方案：
  - 通过 `userInitiatedDisconnect` 严格区分手动断连与非手动断连；
  - 仅在非手动断连（如超距触发监管超时 `status = 8`）且设备已配对（`BOND_BONDED`）时，延迟 1 秒挂起 `connectGatt(..., autoConnect = true, TRANSPORT_LE)`；
  - Windows 端验证脚本补充断连广播保活检查（`ensure_advertising`），确保断连期间广播维持 `STARTED`。
- **实测结果**：✅ 通过。保持 App 前台，手持 K70 走远至超距断连，再走回电脑旁，免人工点击自动回连并恢复 `MTU = 517 B` 与双向文本收发（Windows 日志完整记录多轮自动回连：`16:55:43 断开 → 16:56:20 自动回连并收到 2 条 47 B 文本`、`17:02:22 → 17:02:27`、`17:11:26 → 17:17:01`）。

---

## 三、关键技术结论沉淀
1. **配对与自动回连的分工**：首次配对由主机侧 **SMP** 完成密钥（`IRK` / `LTK`）分发（双端 Numeric Comparison 需在 30 秒 SMP 超时窗口内确认）；配对后的日常自动回连由蓝牙芯片**链路层（LL）**硬件完成——通过 `IRK` 验算广播中的随机地址（`RPA`）映射回真实 MAC，比对过滤名单（Filter Accept List）命中即自动建连，**不依赖应用层持续扫描**，功耗极低。
2. **代码与 PoC 治理**：将 `poc/` 按里程碑拆分为 `poc/m0_ble_adapter/`（M0 硬件裸测）与 `poc/m1_pairing/`（M1 配对联调），Android 端代码在 `android/` 目录持续演进。
