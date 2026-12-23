# BLE 连接心智模型

蓝牙有两套并行的协议栈：经典蓝牙和 BLE。本项目只使用 BLE。

![BLE Architecture](../assets/BLE_Architecture.png)

BLE 降低功耗的三大特点：
- 广播信道精简：把经典蓝牙 32 个查询信道精简为 3 个固定主广播信道，大幅缩短扫描发现、抗干扰重发与建连时的射频开启时间
- 连接间隔休眠（`connInterval`）：建连后的整个维持期间采用类似 Doze 的极低占空比模式，双端只在每隔固定连接间隔（7.5 ms～4.0 s）的锚点瞬间唤醒收发，其余时间射频保持深度休眠。
- 从机延迟（`connPeripheralLatency`）：在空闲无数据可发时，允许外设（Peripheral）合法连续跳过最多 N 个连接事件不唤醒监听，而不触发连接超时断开；一旦有数据需要上报再在下一个锚点立刻唤醒，兼顾低响应延迟与外设端低功耗。


## 1. 分层与职责

<div class="ble-layers-table"></div>

| 层 | 职责（负责解决什么问题） | 接口（向上提供 / 依赖下层） | 我接触过的 |
| --- | --- | --- | --- |
| Application | 定义数据的具体含义和用途 | 通过系统 API 使用 GATT 和 GAP | Windows 测试脚本、nRF Connect、自定义服务 0xFFF0、`stopScan()` / `connectGatt(TRANSPORT_LE)` / `createBond()` |
| GATT | | | GATT数据库：基于ATT平铺的表形式存储系统自带和应用登记的GATT服务，一段连续区域为一个GATT服务。<br>GATT服务：固定1行服务声明+n个[2行特征值（声明+值）+可选行数的特征值描述符]<br>GATT数据库中，每一行在该表内的唯一标识符被称为属性句柄 |
| ATT | | | 对GATT服务的特征值单次写入限制长度为512B，超限在发送端拒绝 |
| GAP | | | |
| SMP | | | 配对绑定：状态`NONE → BONDING → BONDED`、6 位配对码弹窗 |
| L2CAP | | | |
| HCI | 异步指令下发 | | 修改`Filter Accept List`需要先关闭监听再修改 |
| Link Layer | 建立和维护两台设备之间的连接 | | 连接建立：LL_VERSION_IND 版本握手、GATT服务发现；<br>发送广播：可连接广播在建连之后，按照BLE规范关闭广播；连接中断后，硬件不会自行重新发起广播<br />监听广播：按 Filter Accept List 在硬件层过滤空中广播并发起连接 |
| PHY | | | RSSI、物理信道偶发丢包 |

## 2. 建连流程

链路层建连 (LL) → 版本握手与参数协商 (LL) → MTU 协商 (ATT) → 服务发现 (GATT) → 数据收发 (GATT / Application)

Android 端 BLE 通道可用性依赖链：
[应用进程] 进程存活 → 持有 BluetoothGatt 对象
 ──(Binder 跨进程)──
[蓝牙进程] 客户端登记有效 → BLE 物理链路已连接 → GATT 通道就绪（MTU / 服务发现 / CCCD）

## 3. 故障模式

规律：症状出现的层，常常比根因所在的层更高。看到某层报错，要往下查。

<div class="ble-faults-table"></div>

| 症状 | 症状所在层 | 根因可能在 | 怎么区分 | 来源 |
| --- | --- | --- | --- | --- |
| 版本握手超时，对端无回复 | Link Layer | PHY（信号差）<br>对端 Controller 固件 | 缩短距离、去掉遮挡后看 RSSI 和结果是否变化；<br>换硬件对照 | [问题一](../worklogs/M1_BLE连接建立测试.md) |
| 服务发现返回空列表 | GATT | 对端 Controller 固件 | 换一个适配器对照 | [问题二](../worklogs/M1_BLE连接建立测试.md) |
| 停扫描后立即 `createBond()`，0.46s 退回 `BOND_NONE`（`SMP_FAIL`） | SMP | Link Layer<br>PHY（偶发空口丢包） | `logcat` 先报 0x3E(链路层连接建立失败)<br>再报 SMP_FAIL(SMP失败)； | [首次配对排查](../worklogs/M2_Android端BLE通信与配对.md) |
| 单次写入881 B时 App 闪退 | Application | ATT硬约束：单个特征值最大长度512 B，Android 13+ 在JAVA API入口直接拦截 | logcat查看报错详情，对照蓝牙规范和Android接口源码 | [文本超限排查](../worklogs/M3_磁贴无感读取和投送.md) |
| 电脑端停止GATT服务后仍保持BLE连接，Android侧写入依旧异步返回投送成功toast | Application | Android侧的toast提示逻辑出错 | 对Android源码中toast触发条件进行审查 | [异步回执排查](../worklogs/M3_磁贴无感读取和投送.md) |
| 手机断连后 Windows 端仍显示「广播中」，但手机端无法自动回连且主动扫描无广播 | Application | BLE规范：可连接广播建连后，硬件自动停止广播<br>Windows蓝牙协议栈：接收到断连回调之后，既不更新广播状态，也不重发广播指令，如WinRT `AdvertisementStatus()` 缓存态仍为 `Started` | 手机端主动扫描确认空中无广播包，同时对照 Windows 日志无重开广播记录 | [M8 断连假广播排查](../worklogs/M8_传输协议帧化与交互状态收口.md) |
| Android应用在未连接且无BLE广播状态下，频繁点击重新连接和投送剪贴板，导致自动回连失效 | Application | HCI：Host侧HCI管理模块，在并发 `Filter Accept List` 修改请求时，内部状态机协调失败，导致修改后未开启监听<br />Application：毫秒级连续下发多次 `connectGatt` 和 `close`，间接触发底层连续修改 `Filter Accept List` | logcat排查蓝牙协议栈状态机状态、检查HCI中 `Filter Accept List` 内容 | [Issue #1](https://github.com/gavittcandler-cell/seamless-interconnection/issues/1) |

<style>
.ble-layers-table,
.ble-faults-table { display: none; }

.ble-layers-table + table,
.ble-layers-table + figure table,
.ble-faults-table + table,
.ble-faults-table + figure table {
  width: 100%;
  table-layout: fixed;
  word-wrap: break-word;
}

.ble-layers-table + table th:nth-child(1),
.ble-layers-table + figure table th:nth-child(1) { width: 12%; }
.ble-layers-table + table th:nth-child(2),
.ble-layers-table + figure table th:nth-child(2) { width: 25%; }
.ble-layers-table + table th:nth-child(3),
.ble-layers-table + figure table th:nth-child(3) { width: 25%; }
.ble-layers-table + table th:nth-child(4),
.ble-layers-table + figure table th:nth-child(4) { width: 38%; }

.ble-faults-table + table th:nth-child(1),
.ble-faults-table + figure table th:nth-child(1) { width: 22%; }
.ble-faults-table + table th:nth-child(2),
.ble-faults-table + figure table th:nth-child(2) { width: 12%; }
.ble-faults-table + table th:nth-child(3),
.ble-faults-table + figure table th:nth-child(3) { width: 26%; }
.ble-faults-table + table th:nth-child(4),
.ble-faults-table + figure table th:nth-child(4) { width: 28%; }
.ble-faults-table + table th:nth-child(5),
.ble-faults-table + figure table th:nth-child(5) { width: 12%; }
</style>
