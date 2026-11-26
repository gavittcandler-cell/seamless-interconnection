# PoC 验证目录索引

本目录存放各里程碑阶段用于验证技术可行性的独立最小脚本，按验证目标分子目录隔离，避免后续阶段覆盖破坏历史可复现性。

| 目录 | 对应里程碑 | 验证目标 | 说明文档 |
| :--- | :---: | :--- | :--- |
| [m0_ble_adapter/](./m0_ble_adapter/) | M0 | Windows 蓝牙适配器 BLE 外设能力、传统广播（`0xFFF0` + 8B 截断 HMAC）与明文 GATT 双向传输验收 | [README.md](./m0_ble_adapter/README.md) |
| [m1_pairing/](./m1_pairing/) | M1 | Windows 端加密保护（`ENCRYPTION_REQUIRED`）GATT 服务端，配合自研 Android App 验证系统级配对、免确认重连与超距自动回连 | [README.md](./m1_pairing/README.md) |
