# 009 Windows 至 Android 反向文本传输方案

> 关联里程碑：[plan.md](../plan.md)（M9 电脑 → 手机反向文本传输）
> 前置协议：[008-传输协议分片与磁贴状态方案.md](008-传输协议分片与磁贴状态方案.md)

## 1. 目标

在现有 BLE GATT 专用 128-bit 单特征通道与 M8 8 字节大端序分片协议基础上，打通 Windows → Android 反向文本传输闭环。实现 Windows 端通过用户自定义全局快捷键触发剪贴板投送、经由 GATT Notify 分片发送至 Android 端、Android 端后台重组写入系统剪贴板并返回端到端应用层回执、Windows 端收到成功回执后弹出托盘通知的完整流程。

## 2. 协议扩展：应用层接收回执

完全复用 ADR 008 的固定 8 字节大端序帧头与 16 KB 容量上限，双端按方向独立维护发送端 `msgId` 与接收端重组缓冲区。在此基础上，启用帧头预留字段 `msgType` 新增控制信令类型 `0x02`：

### 2.1 消息类型定义

| `msgType` | 含义 | 方向 | 说明 |
| --- | --- | --- | --- |
| `0x01` | UTF-8 剪贴板文本 | 双向（Write / Notify） | 承载原始 UTF-8 文本字节流，单条上限 16,384 字节 |
| `0x02` | 剪贴板接收回执（ACK） | Android → Windows（Write） | 报告 Android 端对指定反向消息的重组与剪贴板写入结果 |

### 2.2 接收回执帧格式（固定 11 字节，单帧）

回执消息固定为单帧（`chunkIndex = 0`、`totalChunks = 1`），由 8 字节标准帧头加 3 字节固定载荷组成，所有多字节整数采用大端序：

| 偏移 | 长度 | 字段 | 说明 |
| --- | --- | --- | --- |
| `0..7` | 8 字节 | 标准帧头 | `version = 0x01`、`msgType = 0x02`、`msgId` 为回执帧自身发送序号、`chunkIndex = 0`、`totalChunks = 1` |
| `8..9` | 2 字节 | `ackedMsgId` | 被确认的 Windows → Android 剪贴板消息 `msgId` |
| `10` | 1 字节 | `resultCode` | `0x00` 表示剪贴板写入成功；`0x01` 表示剪贴板写入失败 |

### 2.3 回执交互机制

- 数据通道维持 GATT Notify：不修改现有专用特征属性与 CCCD 订阅值，规避既有配对设备的 GATT 缓存刷新风险，同时保留 Notify 的高吞吐特性。
- 端到端写入确认：Android 端仅在收齐全部帧、UTF-8 解码并调用 `setPrimaryClip` 写入系统剪贴板后，才通过既有 GATT Write 通道发送 `msgType = 0x02` 回执帧；Windows 端仅在收到 `ackedMsgId` 匹配且 `resultCode == 0x00` 的回执后才判定发送成功并弹出托盘通知。
- 回执超时保护：Windows 端在全部数据帧 Notify 发出后启动 5 秒回执等待计时；超时未收到匹配回执或期间链路断开时，判定本次投送失败并弹出失败提示。

## 3. Windows 端设计

### 3.1 全局快捷键交互与冲突检测

- 触发方式：仅通过用户设置的全局快捷键触发投送，不在托盘右键菜单保留单独的「投送剪贴板到手机」按钮；首次运行默认未设置快捷键。
- 右键菜单入口：在托盘右键菜单中新增「设置投送快捷键...」（已设置时附带显示当前组合键，如「设置投送快捷键 (Ctrl+Alt+V)...」）。
- 设置窗口与录入校验：
  - 点击后弹出轻量原生设置窗口，显示当前生效的快捷键并支持直接按键录入、保存及清除快捷键。
  - 录入规则要求至少包含一个修饰键（Ctrl、Alt、Shift 或 Win）加一个常规主键；主动禁止核心系统与编辑快捷键（`Ctrl+C`、`Ctrl+V`、`Ctrl+X`、`Ctrl+Z`、`Ctrl+A`、`Ctrl+S`、`Alt+F4`）。
  - 常见应用内快捷键风险提示：对于 `Ctrl+Shift+C/V/Z/T/N/W/P` 与 `Ctrl+F/H/W/T/N/R/P/O/Y` 等软件内高频快捷键（不会登记在系统全局热键表中），录入时展示琥珀色用途提示，保存时弹出二次确认窗口，用户确认后仍可保存。
- 实时冲突探测：Windows 未向用户态开放全局快捷键枚举接口；保存时直接调用 `RegisterHotKey` 进行试注册，若返回 `ERROR_HOTKEY_ALREADY_REGISTERED`（1409），说明已被系统或其他运行中程序占用，弹窗提示用户更换组合键并保留原配置不变。
- 持久化与启动兜底：快捷键配置（修饰键掩码与虚拟键码）持久化到 `%LOCALAPPDATA%\SeamlessInterconnection\config.ini`；进程启动时自动注册已保存的快捷键，若启动时被其他程序抢占，则弹出一次托盘警告提示用户重新设置。

### 3.2 剪贴板读取与前置校验

- 对称封装 `ClipboardReader`，在主窗口 STA 线程读取 `CF_UNICODETEXT`，遇到剪贴板占锁时执行最多 5 次、间隔 20 ms 的短时重试。
- 剪贴板为空或非文本内容时直接拦截并提示「剪贴板无文本内容」；转为 UTF-8 后若超过 16,384 字节，直接拦截并提示超出 16 KB 上限。

### 3.3 动态 MTU 追踪与串行 Notify 发送

- 在 `BleGattServer` 中持久化当前会话的 `MaxPduSize`，并订阅 `GattSession::MaxPduSizeChanged` 事件实时更新；发送前按 `min(MaxPduSize - 3, 512)`（下限 20 字节）计算单帧上限。
- 独立维护发送端 `nextOutgoingMsgId`（进程启动随机初始化 1～65535，每发一条新消息递增回绕），复用 `EncodeMessageFrames` 生成分片帧。
- 在 BLE 工作线程中按 `trackedDeviceId` 匹配活跃已订阅客户端，串行调用 `NotifyValueAsync(buffer, client).get()` 逐帧发送；任意一帧发送失败、链路断开或服务重建时立即中止剩余分片并上报失败。
- 并发保护：若上一笔投送仍在发送或等待回执中，新触发的快捷键请求直接提示稍后重试，不打断在途消息。

## 4. Android 端设计

### 4.1 帧重组与反向长文本提速

- 新增与 Windows 端对称的 `FrameReassembler`，复用 `FrameCodec.decodeFrame` 校验帧头，维护单一缓冲区、16 KB 上限与 5 秒半包超时清理；在断连、释放 GATT 或收到 `onServiceChanged` 时同步清空半包。
- 反向长文本提速：收到反向首帧（`chunkIndex == 0`）且 `totalChunks >= 10` 时，由 Android（BLE Central）复用现有 `boostConnectionPriorityIfNeeded` 申请 `CONNECTION_PRIORITY_HIGH`，消息收齐或半包超时后沿用 5 秒防抖自动回退 `CONNECTION_PRIORITY_BALANCED`。

### 4.2 剪贴板写入、回执发送与用户反馈

- 在 `ClipboardHelper` 中新增 `writeText(context, text)`，在主线程调用 `ClipboardManager.setPrimaryClip` 并捕获异常返回布尔结果。
- 写入完成后，无论成功或失败均通过现有 GATT Write 通道向 Windows 发送 11 字节 `msgType = 0x02` 回执帧（不触发手机→电脑的投送结果 Toast）；若此时恰好有手机→电脑的正向文本写入在途，回执帧独立排队等待当前写操作结束后发出，互不串台。
- 用户反馈：应用内日志固定记录接收字节数、写入状态与文本预览；写入成功后弹出 Toast（如「已收到电脑剪贴板: 前20字…」），无通知权限时由 Android 13+ 系统静默忽略，不做额外弹窗打扰。

## 5. 待实测验证项

- **[待实测]** HyperOS（Redmi K70 Ultra）后台写入剪贴板行为：验证息屏、退后台及第三方应用前台三种状态下，前台服务进程调用 `setPrimaryClip` 是否稳定成功以及是否存在系统权限拦截。
- **[待实测]** WinRT `NotifyValueAsync` 连续 33 帧（16 KB）发送稳定性与耗时：验证高优先级提速前后 16 KB 反向传输的丢帧率与端到端耗时。
