"""
M1 阶段验证脚本：Windows 端 BLE 系统级蓝牙配对 (ENCRYPTION_REQUIRED) 与双向 UTF-8 文本收发服务端
"""

import asyncio
import hashlib
import hmac
import struct
import sys
import time
import uuid

from datetime import datetime

from winrt.windows.devices.bluetooth import (
    BluetoothAdapter,
    BluetoothConnectionStatus,
    BluetoothError,
    BluetoothLEDevice,
)
from winrt.windows.devices.bluetooth.genericattributeprofile import (
    GattCharacteristicProperties,
    GattLocalCharacteristicParameters,
    GattProtectionLevel,
    GattServiceProvider,
    GattServiceProviderAdvertisingParameters,
)
from winrt.windows.devices.enumeration import DeviceInformation
from winrt.windows.storage.streams import DataReader, DataWriter


def ts() -> str:
    return datetime.now().strftime("%H:%M:%S.%f")[:-3]


# 16-bit UUID 展开为标准 128-bit UUID（Windows WinRT 识别蓝牙基准模板后会自动按 16-bit 广播）
SERVICE_UUID_16 = 0xFFF0
CHAR_UUID_16 = 0xFFF1
SERVICE_UUID = uuid.UUID(f"0000{SERVICE_UUID_16:04x}-0000-1000-8000-00805f9b34fb")
CHAR_UUID = uuid.UUID(f"0000{CHAR_UUID_16:04x}-0000-1000-8000-00805f9b34fb")

# 广播用 Service Data 测试标签
DEMO_MASTER_KEY = b"demo-master-key-32-bytes-for-poc"
TIME_WINDOW_SEC = 60


def compute_truncated_hmac_8b() -> tuple[int, bytes]:
    window_id = int(time.time()) // TIME_WINDOW_SEC
    full_mac = hmac.new(
        DEMO_MASTER_KEY, struct.pack(">Q", window_id), hashlib.sha256
    ).digest()
    return window_id, full_mac[:8]


def bytes_to_ibuffer(data: bytes):
    writer = DataWriter()
    writer.write_bytes(data)
    return writer.detach_buffer()


def ibuffer_to_bytes(buf) -> bytes:
    reader = DataReader.from_buffer(buf)
    length = reader.unconsumed_buffer_length
    out = bytearray(length)
    reader.read_bytes(out)
    return bytes(out)


async def main():
    adapter = await BluetoothAdapter.get_default_async()
    if adapter is None:
        print("[ERROR] 未检测到本机蓝牙适配器。")
        sys.exit(1)

    print("=== 本机蓝牙适配器信息 ===")
    print(f"  DeviceId                      : {adapter.device_id}")
    print(f"  IsLowEnergySupported          : {adapter.is_low_energy_supported}")
    print(f"  IsPeripheralRoleSupported     : {adapter.is_peripheral_role_supported}")
    print(f"  IsExtendedAdvertisingSupported: {adapter.is_extended_advertising_supported}")
    print(f"  MaxAdvertisementDataLength    : {adapter.max_advertisement_data_length} B")

    if not adapter.is_peripheral_role_supported:
        print("[ERROR] 当前蓝牙适配器不支持 BLE Peripheral 角色。")
        sys.exit(1)

    # 1. 创建 GATT Service (0xFFF0)
    svc_result = await GattServiceProvider.create_async(SERVICE_UUID)
    if svc_result.error != BluetoothError.SUCCESS:
        print(f"[ERROR] 创建 GattServiceProvider 失败: {svc_result.error}")
        sys.exit(1)

    provider = svc_result.service_provider

    # 2. 在 Service 下挂载需要加密/系统配对的双向文本 Characteristic (0xFFF1)
    char_params = GattLocalCharacteristicParameters()
    char_params.characteristic_properties = (
        GattCharacteristicProperties.READ
        | GattCharacteristicProperties.WRITE
        | GattCharacteristicProperties.WRITE_WITHOUT_RESPONSE
        | GattCharacteristicProperties.NOTIFY
    )
    protection_level = GattProtectionLevel.ENCRYPTION_REQUIRED
    char_params.read_protection_level = protection_level
    char_params.write_protection_level = protection_level
    char_params.user_description = "M1 Paired Text Transfer Channel"

    char_result = await provider.service.create_characteristic_async(
        CHAR_UUID, char_params
    )
    if char_result.error != BluetoothError.SUCCESS:
        print(f"[ERROR] 创建 Characteristic 失败: {char_result.error}")
        sys.exit(1)

    text_char = char_result.characteristic
    loop = asyncio.get_running_loop()

    # 处理手机端 Read 请求
    def on_read_requested(sender, args):
        deferral = args.get_deferral()

        async def _handle():
            try:
                req = await args.get_request_async()
                reply = "Hello from Windows M1 GATT Server!".encode("utf-8")
                req.respond_with_value(bytes_to_ibuffer(reply))
                print(f"\n[READ] 手机读取通道 -> 已返回 {len(reply)} B", flush=True)
            finally:
                deferral.complete()

        loop.call_soon_threadsafe(asyncio.create_task, _handle())

    # 处理手机端 Write 请求（手机 -> 电脑 文本传输）
    def on_write_requested(sender, args):
        deferral = args.get_deferral()

        async def _handle():
            try:
                req = await args.get_request_async()
                raw = ibuffer_to_bytes(req.value)
                text = raw.decode("utf-8", errors="replace")
                print(
                    f"\n[手机 -> 电脑] 收到 {len(raw)} B | HEX: {raw.hex(' ').upper()}\n"
                    f"               UTF-8 文本: {text}",
                    flush=True,
                )
                if req.option == 0:  # GattWriteOption.WRITE_WITH_RESPONSE
                    req.respond()
            finally:
                deferral.complete()

        loop.call_soon_threadsafe(asyncio.create_task, _handle())

    # 监听手机端 Notify 订阅变化，并打印协商后的 ATT MTU (max_pdu_size)
    def on_subscribed_clients_changed(sender, args):
        clients = list(sender.subscribed_clients)
        print(f"\n[连接/订阅变化] 当前订阅 Notify 的客户端数: {len(clients)}", flush=True)
        for idx, client in enumerate(clients, 1):
            mtu = client.session.max_pdu_size
            print(
                f"  客户端 #{idx}: DeviceId={client.session.device_id.id} | "
                f"协商后 MTU(MaxPduSize)={mtu} B (单次最大有效载荷={mtu - 3} B)",
                flush=True,
            )

            def _on_mtu_changed(session, _args, i=idx):
                new_mtu = session.max_pdu_size
                print(
                    f"\n[MTU 更新] 客户端 #{i}: 新 MTU={new_mtu} B (单次最大有效载荷={new_mtu - 3} B)",
                    flush=True,
                )

            client.session.add_max_pdu_size_changed(_on_mtu_changed)

    text_char.add_read_requested(on_read_requested)
    text_char.add_write_requested(on_write_requested)
    text_char.add_subscribed_clients_changed(on_subscribed_clients_changed)

    # 3. 构造 Service Data 并启动可连接广播（提前构造 adv_params，便于断连或广播中止时保活重启）
    window_id, tag_8b = compute_truncated_hmac_8b()
    adv_params = GattServiceProviderAdvertisingParameters()
    adv_params.is_connectable = True
    adv_params.is_discoverable = True
    adv_params.service_data = bytes_to_ibuffer(tag_8b)
    shutting_down = False

    def ensure_advertising(trigger: str):
        if shutting_down:
            return
        status_name = provider.advertisement_status.name
        if status_name != "STARTED":
            print(
                f"\n[{ts()}] [广播保活] 触发源={trigger}，当前状态={status_name}，尝试重新开启广播...",
                flush=True,
            )
            try:
                provider.start_advertising(adv_params)
            except Exception as exc:
                print(f"[{ts()}] [广播保活] 重启广播异常: {exc}", flush=True)

    # 2.5 启动 BLE 实时建连/断连状态监测 (DeviceWatcher) 与广播状态监听
    connected_devices: dict[str, str] = {}
    ble_selector = BluetoothLEDevice.get_device_selector_from_connection_status(
        BluetoothConnectionStatus.CONNECTED
    )
    watcher = DeviceInformation.create_watcher_aqs_filter(ble_selector)

    def on_ble_connected(_sender, dev_info):
        name = dev_info.name or "(未命名)"
        connected_devices[dev_info.id] = name
        print(
            f"\n[{ts()}] [BLE 已建连] Name={name} | Id={dev_info.id}",
            flush=True,
        )

    def on_ble_disconnected(_sender, dev_update):
        name = connected_devices.pop(dev_update.id, "(未知设备)")
        print(
            f"\n[{ts()}] [BLE 已断开] Name={name} | Id={dev_update.id} | 当前广播状态={provider.advertisement_status.name}",
            flush=True,
        )
        loop.call_soon_threadsafe(ensure_advertising, "BLE断开")

    def on_adv_status_changed(sender, args):
        print(
            f"\n[{ts()}] [广播状态变化] Status={args.status.name} | Error={args.error.name}",
            flush=True,
        )
        if args.status.name in ("STOPPED", "ABORTED") and not shutting_down:
            loop.call_soon_threadsafe(
                lambda: loop.call_later(1.0, ensure_advertising, f"状态变更({args.status.name})")
            )

    watcher.add_added(on_ble_connected)
    watcher.add_removed(on_ble_disconnected)
    watcher.start()
    provider.add_advertisement_status_changed(on_adv_status_changed)

    provider.start_advertising(adv_params)
    await asyncio.sleep(0.5)

    print("\n=== M1 BLE 系统配对与双向文本服务端已启动 ===")
    print(f"  广播状态 (AdvertisementStatus) : {provider.advertisement_status.name}")
    print(f"  安全保护级别 (ProtectionLevel) : {protection_level.name}")
    print(f"  Service UUID (16-bit)          : 0x{SERVICE_UUID_16:04X} ({SERVICE_UUID})")
    print(f"  Characteristic UUID (16-bit)   : 0x{CHAR_UUID_16:04X} ({CHAR_UUID})")
    print(f"  时间窗口编号                   : {window_id} (窗口={TIME_WINDOW_SEC}s)")
    print(f"  8B 截断 HMAC-SHA256 (HEX)      : {tag_8b.hex(' ').upper()}")
    print("\n操作指引：")
    print("  1. 在 Android M1 App 中点击「扫描设备」，点击本机电脑发起建连与首次系统蓝牙配对；")
    print("  2. 在手机和 Windows 右下角通知栏确认相同的 6 位配对码完成绑定；")
    print("  3. 手机端点击「发送文本」（测 手机 -> 电脑），在此终端输入文本回车（测 电脑 -> 手机）；")
    print("  4. 手机端点击「断开连接」后再点「重连已配对」，验证手动断连免确认重连；")
    print("  5. 保持连接状态下将手机拿远至超距断连，再走回电脑旁，验证免操作自动回连与双向文本恢复；")
    print("  6. 输入 /quit 或按 Ctrl+C 停止广播并退出。\n", flush=True)

    # 4. 终端输入循环（电脑 -> 手机 文本推送）
    try:
        while True:
            line = await asyncio.to_thread(sys.stdin.readline)
            if not line:
                await asyncio.sleep(0.5)
                continue
            msg = line.rstrip("\r\n")
            if msg == "/quit":
                break
            if not msg:
                continue

            clients = list(text_char.subscribed_clients)
            if not clients:
                print("[提示] 当前没有手机订阅 0xFFF1 的 Notify，请先完成配对并等待通道就绪。", flush=True)
                continue

            payload = msg.encode("utf-8")
            results = await text_char.notify_value_async(bytes_to_ibuffer(payload))
            for idx, r in enumerate(results, 1):
                mtu = r.subscribed_client.session.max_pdu_size
                print(
                    f"[电脑 -> 手机 #{idx}] 已发送 {len(payload)} B (MTU={mtu} B) | 状态: {r.status.name}",
                    flush=True,
                )
    except (KeyboardInterrupt, asyncio.CancelledError):
        pass
    finally:
        shutting_down = True
        watcher.stop()
        provider.stop_advertising()
        print(f"\n[{ts()}] [INFO] 已停止 BLE 广播与连接监测并退出。", flush=True)


if __name__ == "__main__":
    asyncio.run(main())
