# BLE 连接心智模型

蓝牙有两套并行的协议栈：经典蓝牙和 BLE。本项目只使用 BLE。

![BLE Architecture](../assets/BLE_Architecture.png)

## 1. 分层与职责

| 层 | 职责（负责解决什么问题） | 接口（向上提供 / 依赖下层） | 我接触过的 |
| :--- | :--- | :--- | :--- |
| Application | 定义数据的具体含义和用途 | 通过系统 API 使用 GATT 和 GAP | Windows 测试脚本、nRF Connect、自定义服务 0xFFF0 |
| GATT | | | |
| ATT | | | |
| GAP | | | |
| SMP | | | |
| L2CAP | | | |
| HCI | | | |
| Link Layer | 建立和维护两台设备之间的连接 | | LL_VERSION_IND 版本握手 |
| PHY | | | RSSI |

## 2. 建连流程

链路层建连 (LL) → 版本握手与参数协商 (LL) → MTU 协商 (ATT) → 服务发现 (GATT) → 数据收发 (GATT / Application)

## 3. 故障模式

规律：症状出现的层，常常比根因所在的层更高。看到某层报错，要往下查。

| 症状 | 症状所在层 | 根因可能在 | 怎么区分 | 来源 |
| :--- | :--- | :--- | :--- | :--- |
| 版本握手超时，对端无回复 | Link Layer | PHY（信号差）<br />对端 Controller 固件 | 缩短距离、去掉遮挡后看 RSSI 和结果是否变化；<br />换硬件对照 | [问题一](../worklogs/BLE连接建立测试.md) |
| 服务发现返回空列表 | GATT | 对端 Controller 固件 | 换一个适配器对照 | [问题二](../worklogs/BLE连接建立测试.md) |
