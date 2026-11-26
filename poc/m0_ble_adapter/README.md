# BLE 传统广播与 GATT 硬件验收测试方案

用于验证 Windows 电脑蓝牙适配器是否支持作为 **BLE 外设（Peripheral / GATT Server）** 与 Android 手机完成低功耗发现、稳定建连、服务发现及双向 UTF-8 文本传输。

## 1. 环境准备

### 1.1 Windows 端（被测电脑）
- 系统：Windows 10 / 11
- Python：3.10+（已在 Python 3.14 验证）
- 安装 WinRT 蓝牙依赖包：
  ```powershell
  pip install winrt-runtime winrt-Windows.Foundation winrt-Windows.Foundation.Collections winrt-Windows.Storage.Streams winrt-Windows.Devices.Bluetooth winrt-Windows.Devices.Bluetooth.GenericAttributeProfile winrt-Windows.Devices.Bluetooth.Advertisement winrt-Windows.Devices.Enumeration
  ```

### 1.2 Android 端（测试手机）
- 开启系统蓝牙
- 安装通用 BLE 调试工具：**nRF Connect for Mobile**
- （推荐）开启开发者选项并连接 **ADB**，用于抓取蓝牙协议栈底层日志（`logcat`）精准定位链路层缺陷

---

## 2. 最小测试程序说明

脚本路径：[ble_gatt_verify.py](./ble_gatt_verify.py)

运行命令：
```powershell
python -u poc/m0_ble_adapter/ble_gatt_verify.py
```

脚本能力：
1. 读取并打印本机 `BluetoothAdapter` 硬件能力（是否支持 BLE、Peripheral 角色、扩展广播、最大广播数据长度）；
2. 创建 16-bit GATT Service（`0xFFF0`），挂载支持 `Read` / `Write` / `WriteWithoutResponse` / `Notify` 的 Characteristic（`0xFFF1`）；
3. 按「`Service Data - 16-bit UUID (0x16)` + `8B 截断 HMAC-SHA256`」结构开启 BLE 可连接传统广播；
4. 通过 WinRT `DeviceWatcher` 实时打印 BLE 建连/断连日志、协商后的 `MTU (MaxPduSize)` 及双向 UTF-8 文本内容。

---

## 3. 四阶段硬件验收流程

> **ADB 自动化执行约定（面向 Agent / 自动化测试）**：
> 当 `adb devices` 已连接可用测试手机时，**阶段 2~4 必须默认通过 ADB 自动完成，不要要求用户手动在手机上点击**（仅在未连接 ADB、需要物理插拔/解锁屏幕或系统级权限弹窗无法注入时才提示人工介入）。
> - **拉起应用**：`adb -s <serial> shell monkey -p no.nordicsemi.android.mcp -c android.intent.category.LAUNCHER 1`
> - **界面感知（非截图）**：通过 `adb -s <serial> shell uiautomator dump /sdcard/ui.xml` 拉取 UI 层级树 XML，解析控件的 `text`、`content-desc`、`resource-id` 及 `bounds` 矩形中心点，而非依赖截图识别。
> - **交互执行**：使用 `adb -s <serial> shell input tap <x> <y>` 与 `input swipe` 完成扫描、筛选、展开、3 次断开/重连、开启 `Notify` 及读取；弹出输入法导致对话框位置上移时，需重新 `uiautomator dump` 获取 `SEND` 按钮最新坐标。
> - **中文与长文本写入**：`input text` 仅支持 ASCII，发送中英文混合 UTF-8 文本时，可直接使用 nRF Connect 写入弹窗默认的 `BYTE ARRAY` 模式，将 UTF-8 字节转为十六进制 ASCII 字符串后通过 `input text` 填入并点击 `SEND`。
> - **双通道核验**：应用层数据（`Advertising type`、`Service Data`、`0xFFF0`/`0xFFF1` 列表、电脑推送后的 `Value`）直接从 UI 层级树读取；建连耗时、MTU 协商及链路层异常通过 `adb -s <serial> logcat -d` 校验。

### 阶段 1：硬件识别与 WinRT 角色能力检查（10 秒）
1. 在 PowerShell 查看蓝牙适配器芯片 ID（`VID/PID`）与驱动：
   ```powershell
   Get-PnpDevice -Class Bluetooth | Select-Object Status, FriendlyName, Manufacturer, InstanceId | Format-Table -AutoSize
   ```
2. 启动 `python -u poc/m0_ble_adapter/ble_gatt_verify.py`，检查输出：
   - **通过标准**：`IsLowEnergySupported = True`、`IsPeripheralRoleSupported = True`、`AdvertisementStatus = STARTED`。
   - **淘汰判据**：`IsPeripheralRoleSupported = False` 或无法识别适配器。

### 阶段 2：BLE 传统广播与 `Service Data` 完整性验证（1 分钟）
1. 手机打开 **nRF Connect** → `SCANNER` 页 → 展开顶部筛选栏，在 `Raw data (0x)` 中输入 `F0FF`（16-bit UUID `0xFFF0` 的小端序）；
2. 点击 `SCAN`，找到本机电脑名称对应的广播条目后点击 `STOP SCANNING` 定格；
3. 展开条目核对：
   - **通过标准**：`Advertising type` 为 `Legacy`；`Service Data` 显示 `UUID: 0xFFF0` 且 `Data` 与电脑终端打印的 `8B 截断 HMAC-SHA256` 完全一致。
   - **缺陷判据**：扫不到广播，或 `Service Data` 丢失/内容错误。

### 阶段 3：链路层握手与 GATT 服务发现稳定性测试（核心排雷项，2 分钟）
1. 手机连接 ADB（或在 nRF Connect 连接页将日志级别切为 `DEBUG`），点击目标设备右侧 `CONNECT`；
2. 重复执行 **「断开 → 重连」3 次**，在电脑端用 ADB 检查 Android 蓝牙底层协议栈日志：
   ```powershell
   adb logcat -d | Select-String -Pattern "BluetoothGatt: connect|onClientConnectionState|bta_gattc_start_discover|BTM_ReadRemoteVersion|gatts_process_mtu_req|onServicesDiscovered|Error 34|Error 8|LMP_RESPONSE"
   ```
3. **判定标准**：
   - **通过标准**：
     - 从 `connect()` 到 `Services discovered` 耗时 **≤ 3 秒**；
     - `CLIENT` 标签页稳定刷出 `0xFFF0` 服务及其下的 `0xFFF1` 通道；
     - 3 次重连全部成功，且持续在线 **≥ 2 分钟**不异常断开。
   - **固件缺陷判据**：
     - 反复出现 `BTM_ReadRemoteVersion: Remote version information is invalid`（`lmp_ver: 0, manufacturer_id: 0`）；
     - 出现 `Pausing service discovery till remote version is read` 卡死超 10 秒；
     - 返回 `No services found`（空服务表）；
     - 约 40 秒后报 `Error 34 (0x22): GATT CONN LMP TIMEOUT` 或频繁报 `Error 8 (0x8): GATT CONN TIMEOUT`。

### 阶段 4：GATT 双向文本传输与 MTU 实测（1 分钟）
1. 在 nRF Connect `CLIENT` 页展开 `0xFFF0` → `0xFFF1`：
   - 点击 `↓↓↓` 开启 `Notify` 订阅，观察电脑终端打印的协商后 `MTU`（如 `247 B` 或 `517 B`）；
   - 点击 `↑`（`Write`），将类型改为 `TEXT`，分别发送短文本（`< 20 B`）与长中英文文本（`> 100 B`），核对电脑终端解码无乱码；
   - 在电脑终端输入中英文文本回车，核对手机 `0xFFF1` 的 `Value` 实时收到且无乱码。

---

## 4. 历史实测记录

| 测试日期 | 蓝牙适配器 / 芯片 | 驱动 | 广播验证 | 建连与服务发现 | 结论 |
| :--- | :--- | :--- | :---: | :--- | :--- |
| 2026-11-24 | `USB\VID_10D7&PID_B012`（炬芯 Actions ATS2851） | Microsoft 通用驱动 `bth.inf` | ✅ 通过（Legacy, `0xFFF0` + 8B HMAC） | ❌ 失败：`LL_VERSION_IND` 拖延 32s 或 40s 无回复，服务发现返回 `No services found`，触发 `Error 34` / `Error 8` 断连 | **不通过（固件缺陷）**，建议换用 Realtek RTL8761B/BW（`VID_0BDA`）或 Intel AX200/AX210（`VID_8087`） |
| 2026-11-25 | `USB\VID_0BDA&PID_B851&MI_00`（绿联 Ugreen Bluetooth 5.4 Adapter，Realtek 方案） | Ugreen Semiconductor Corp. `2.1071.2412.2702`（`oem21.inf`） | ✅ 通过（Legacy, `0xFFF0` + 8B HMAC，RSSI `-48 dBm`） | ✅ 通过：3 次重连均 < 1s（0.58s / 0.27s / 0.96s），稳定刷出 `0xFFF0`/`0xFFF1`，持续在线 > 2m45s 零异常；MTU 协商 `517 B`，双向中英文短/长文本（14 B / 87 B / 138 B）无乱码 | **通过（验收合格）**（注：首次插入为 `VID_0BDA&PID_1A2B` 虚拟光驱模式，运行内置 `Setup.exe` 后切换为正式蓝牙适配器） |
| 2026-11-26 | `USB\VID_33FA&PID_0012&REV_8891`（`BARROT Bluetooth 6.0 Adapter`，百瑞互联 Barrot 方案，OUI `04:7F:0E`） | Microsoft 通用驱动 `bth.inf` `10.0.26100.9444`（无内置/预装厂商驱动） | ❌ 失败：WinRT 返回 `STARTED`，但 K70 按 `F0FF` / 设备名 / 本机 MAC 扫均无广播 | ⏭️ 跳过（阶段 2 未通过） | **不通过（Controller 假成功）**；ETW 抓包实锤 Host 已下发 5 条 LE 广播 HCI 指令且均返回 `0x00 (Success)`，但空中无广播发出，不建议用于开发测试 |
