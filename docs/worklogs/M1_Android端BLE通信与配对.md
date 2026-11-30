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

问题背景：
在设备进行首次系统级蓝牙配对时，初版android侧代码在停止扫描之后，在未建连情况下直接调用createBond()进行建连，间隔实测15ms。底层实测选择的连接类型为LE连接，由系统蓝牙协议栈负责建连。停止扫描和createBond()为异步请求

问题表现：
在createBond()中的建连环节，手机蓝牙模块未接收到连接请求的回包，未建立连接并导致后续配对失败。
logcat内容：先返回0x3E表示建连失败，再收到SMP_FAIL，定位为链路层问题而非SMP问题

原因分析：
android侧主机协议栈下发了建连指令，根据单边日志，无法确定具体出错环节。归纳可能原因如下：
建连请求发送路径：
1.android蓝牙模块在异步请求中出现时序竞争，导致未实际发包；
2.空中丢包
3.windows蓝牙适配器接收处理问题
建连请求响应路径：
1.windows蓝牙适配器处理发包问题
2.空中丢包
3.android蓝牙模块接收处理问题

实验验证：
前提：受限于application和controller之间的黑盒隔离、缺少空口抓包设备，本次不对硬件、物理信道层面进行测试
实验情况：修改android侧代码，在停止扫描之后，引入200ms延时。再通过connectGatt()建立指定的BLE连接，最后进行createBond()。
实验结果：成功建连。后续未进行首次配对的反复测试

结果分析：
大概率为application层的stopScan()和createBond()异步请求在蓝牙模块上造成的时序竞争问题
小概率为硬件、物理信道层面的偶发丢包
可多次测试首次配对场景确定真实原因

结论：
在application层发起可能引起硬件射频状态转变的异步请求时，可能出现时序竞争导致错误。
修改的代码将建连和绑定解耦，引入状态容错并确定了建连类型；增加延迟避免可能的时序竞争