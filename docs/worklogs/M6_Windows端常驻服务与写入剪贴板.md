背景：在 M4/M5 联调过程中提前复现了 Windows 端 BLE 协议栈假死与重配异常，针对 Windows 蓝牙在长期运行及开关重置后的稳定性进行排查与对照实验，作为 M6 阶段的前置记录。

日期：2026-12-14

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
