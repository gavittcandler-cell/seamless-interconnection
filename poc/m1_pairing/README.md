# M1 系统级蓝牙配对与双向文本联调验证脚本

用于在 **M1 阶段**配合自研 Android 应用（`android/`），验证系统级蓝牙配对（SMP Bonding）、双向 UTF-8 文本收发、手动断连免确认重连以及超距断连后的自动回连。

## 1. 启动命令

```powershell
python -u poc/m1_pairing/ble_m1_pairing_verify.py
```

脚本路径：[ble_m1_pairing_verify.py](./ble_m1_pairing_verify.py)

## 2. 与 M0 脚本的核心差异

- **安全保护级别**：将 `0xFFF1` 特征的读写保护级别设为 `GattProtectionLevel.ENCRYPTION_REQUIRED`（要求系统级蓝牙配对加密链路），而 M0 脚本保持 `PLAIN`（明文裸测硬件能力）。
- **断连广播保活**：新增 `ensure_advertising()` 兜底逻辑，在手机断开或广播状态异常变为 `STOPPED`/`ABORTED` 时自动重启广播，确保超距断连后手机靠近可稳定触发自动回连。

## 3. 联调验证步骤

1. 在电脑端启动 `python -u poc/m1_pairing/ble_m1_pairing_verify.py`，确认 `AdvertisementStatus = STARTED`、`ProtectionLevel = ENCRYPTION_REQUIRED`。
2. 在 Android 手机打开 **Seamless BLE M1**，点击「扫描设备」，点击本机电脑发起建连与首次系统蓝牙配对。
3. 在手机与 Windows 右下角通知栏核对 6 位配对码并双端确认（需在 30 秒 SMP 超时窗口内完成）。
4. 通道进入「已就绪（可双向收发）」后：
   - 手机点击「发送文本」，核对电脑终端 UTF-8 解码无乱码；
   - 电脑终端输入中英文文本回车，核对手机界面实时收到无乱码。
5. **手动断连免确认重连**：手机点击「断开连接」，再点击「重连已配对」，确认零配对弹窗直接恢复通道。
6. **超距断连自动回连**：保持连接并保持 App 在前台，将手机拿远至触发监管超时断连（`status=8`）并进入「等待靠近自动回连…」，再走近电脑旁，确认免人工点击自动恢复 `MTU = 517 B` 与双向文本收发。
