package com.seamless.interconnection

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid

data class DiscoveredDevice(
    val device: BluetoothDevice,
    val name: String,
    val address: String,
    val rssi: Int,
    val bondState: Int,
    val serviceDataHex: String,
)

interface BleClientListener {
    fun onLog(message: String)
    fun onStateChanged(stateText: String, deviceName: String?, address: String?, bondState: Int?, mtu: Int?)
    fun onDevicesUpdated(devices: List<DiscoveredDevice>)
    fun onMessageReceived(text: String, byteLength: Int)
    fun onMessageSent(text: String, byteLength: Int, success: Boolean, status: Int)
}

@SuppressLint("MissingPermission")
class BleClientManager(
    private val context: Context,
    private val listener: BleClientListener,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager.adapter
    private val prefs = context.getSharedPreferences(BleConstants.PREFS_NAME, Context.MODE_PRIVATE)

    private val discoveredMap = LinkedHashMap<String, DiscoveredDevice>()
    private var isScanning = false
    private var gatt: BluetoothGatt? = null
    private var textCharacteristic: BluetoothGattCharacteristic? = null
    private var currentDevice: BluetoothDevice? = null
    private var pendingBondDevice: BluetoothDevice? = null
    private var pendingWriteText: String? = null
    private var pendingWriteTotalBytes: Int = 0
    private val writeQueue = ArrayDeque<ByteArray>()
    private var currentMtu: Int = 23
    private var isChannelReady = false
    private var receiverRegistered = false
    private var userInitiatedDisconnect = false
    private var isAutoReconnecting = false
    private var pendingReconnectRunnable: Runnable? = null
    private var queuedSendText: String? = null
    private var queuedSendTimeoutRunnable: Runnable? = null

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device: BluetoothDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            } ?: return

            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            val prevState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE)
            val target = pendingBondDevice ?: currentDevice
            if (target != null && device.address != target.address) return

            log("配对状态变化: ${device.name ?: device.address} | ${bondStateName(prevState)} -> ${bondStateName(state)}")
            updateDeviceBondInList(device.address, state)

            when (state) {
                BluetoothDevice.BOND_BONDING -> {
                    notifyState("配对中（请在系统弹窗确认）", device)
                }
                BluetoothDevice.BOND_BONDED -> {
                    saveLastBonded(device)
                    pendingBondDevice = null
                    val activeGatt = gatt
                    val ch = textCharacteristic
                    if (activeGatt != null && ch != null && !isChannelReady) {
                        log("系统配对完成 (BOND_BONDED)，继续开启 Notify 订阅...")
                        enableNotifications(activeGatt, ch)
                    } else if (activeGatt == null) {
                        log("系统配对完成 (BOND_BONDED)，自动发起 GATT 建连...")
                        connectGattInternal(device)
                    } else {
                        notifyState("已就绪（可双向收发）", device)
                    }
                }
                BluetoothDevice.BOND_NONE -> {
                    if (prevState == BluetoothDevice.BOND_BONDING) {
                        pendingBondDevice = null
                        log("系统配对失败或被取消")
                        notifyState("配对未完成", device)
                    }
                }
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val targetParcel = ParcelUuid(BleConstants.SERVICE_UUID)
            val hasServiceUuid = record.serviceUuids?.contains(targetParcel) == true
            val serviceData = record.getServiceData(targetParcel)
            if (!hasServiceUuid && serviceData == null) return

            val device = result.device
            val name = device.name ?: record.deviceName ?: "(未命名)"
            val hex = serviceData?.joinToString(" ") { "%02X".format(it) } ?: "-"
            val entry = DiscoveredDevice(
                device = device,
                name = name,
                address = device.address,
                rssi = result.rssi,
                bondState = device.bondState,
                serviceDataHex = hex,
            )
            val isNew = !discoveredMap.containsKey(device.address)
            discoveredMap[device.address] = entry
            if (isNew) {
                log("发现目标设备: $name (${device.address}) | RSSI=${result.rssi} dBm | ${bondStateName(device.bondState)} | Data=$hex")
            }
            mainHandler.post { listener.onDevicesUpdated(discoveredMap.values.toList()) }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            log("BLE 扫描失败, errorCode=$errorCode")
            notifyState("扫描失败 ($errorCode)", currentDevice)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            val dev = g.device
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                val wasAutoWaiting = isAutoReconnecting
                isChannelReady = false
                isAutoReconnecting = false
                textCharacteristic = null
                g.close()
                if (gatt === g) gatt = null

                if (userInitiatedDisconnect) {
                    log("BLE 连接已手动断开 (${dev.name ?: dev.address})")
                    notifyState("已手动断开", dev)
                    return
                }

                val reasonLabel = when (status) {
                    8 -> "链路监管超时/超距断连 (status=8)"
                    19 -> "对端主动断开 (status=19)"
                    22 -> "本地主动断开 (status=22)"
                    0 -> "连接断开 (status=0)"
                    else -> "连接异常断开 (status=$status)"
                }
                log("检测到非手动断连: $reasonLabel (${dev.name ?: dev.address})")

                if (dev.bondState == BluetoothDevice.BOND_BONDED) {
                    val delayMs = if (wasAutoWaiting) 2000L else 1000L
                    log("设备已配对 (BOND_BONDED)，${delayMs / 1000} 秒后切入 autoConnect=true 等待靠近自动回连...")
                    notifyState("超距/意外断开，等待靠近自动回连...", dev)
                    scheduleAutoReconnect(dev, delayMs)
                } else {
                    notifyState("连接断开 (status=$status)", dev)
                }
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val fromAuto = isAutoReconnecting
                isAutoReconnecting = false
                if (fromAuto) {
                    log("[自动回连成功] 链路层已重新建连 (${dev.name ?: dev.address})，正在恢复 MTU 与 GATT 文本通道...")
                } else {
                    log("链路层已建连 (${dev.name ?: dev.address})，请求 MTU=${BleConstants.REQUESTED_MTU}...")
                }
                notifyState("已建连，正在协商 MTU...", dev)
                val requested = g.requestMtu(BleConstants.REQUESTED_MTU)
                if (!requested) {
                    log("requestMtu 返回 false，直接发起 GATT 服务发现")
                    g.discoverServices()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            currentMtu = mtu
            log("MTU 协商完成: MTU=$mtu B (单包最大载荷=${mtu - 3} B, status=$status)，发起 GATT 服务发现...")
            notifyState("正在发现 GATT 服务...", g.device)
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("GATT 服务发现失败: status=$status")
                notifyState("服务发现失败 ($status)", g.device)
                return
            }
            val service = g.getService(BleConstants.SERVICE_UUID)
            if (service == null) {
                log("未找到目标服务 0xFFF0（共发现 ${g.services.size} 个服务）")
                notifyState("未找到 0xFFF0 服务", g.device)
                return
            }
            val ch = service.getCharacteristic(BleConstants.CHAR_UUID)
            if (ch == null) {
                log("找到 0xFFF0 服务，但缺少特征 0xFFF1")
                notifyState("缺少 0xFFF1 特征", g.device)
                return
            }
            textCharacteristic = ch
            if (g.device.bondState != BluetoothDevice.BOND_BONDED) {
                log("已发现 0xFFF0 / 0xFFF1，设备未配对，在当前 BLE 连接上发起系统配对 (createBond)...")
                pendingBondDevice = g.device
                notifyState("配对中（请在手机与电脑弹窗确认）", g.device)
                val started = g.device.createBond()
                if (!started) {
                    log("createBond() 返回 false，尝试直接订阅以触发系统加密配对...")
                    pendingBondDevice = null
                    enableNotifications(g, ch)
                }
                return
            }

            log("已发现 0xFFF0 / 0xFFF1，设备已配对 (BOND_BONDED)，免确认直接开启 Notify 订阅...")
            enableNotifications(g, ch)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == BleConstants.CCCD_UUID) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    isChannelReady = true
                    saveLastBonded(g.device)
                    log("Notify 订阅成功 (0x2902)，双向文本通道已就绪！")
                    notifyState("已就绪（可双向收发）", g.device)
                    flushQueuedSendIfAny()
                } else {
                    log("Notify 订阅失败: status=$status（若需配对，请等待系统弹窗）")
                    notifyState("订阅失败 (status=$status)", g.device)
                }
            }
        }

        // Android 13+ (API 33+)
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == BleConstants.CHAR_UUID) {
                handleIncomingBytes(value)
            }
        }

        // Android 12 及以下 (API <= 32)
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                characteristic.uuid == BleConstants.CHAR_UUID
            ) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                handleIncomingBytes(value)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (characteristic.uuid != BleConstants.CHAR_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                val failedText = pendingWriteText ?: ""
                val totalLen = pendingWriteTotalBytes
                pendingWriteText = null
                pendingWriteTotalBytes = 0
                writeQueue.clear()
                mainHandler.post { listener.onMessageSent(failedText, totalLen, false, status) }
                return
            }

            if (writeQueue.isNotEmpty()) {
                val nextChunk = writeQueue.removeFirst()
                val ok = writeCharacteristicCompat(g, characteristic, nextChunk)
                if (!ok) {
                    val failedText = pendingWriteText ?: ""
                    val totalLen = pendingWriteTotalBytes
                    pendingWriteText = null
                    pendingWriteTotalBytes = 0
                    writeQueue.clear()
                    mainHandler.post { listener.onMessageSent(failedText, totalLen, false, -1) }
                }
                return
            }

            val sent = pendingWriteText ?: ""
            val totalLen = pendingWriteTotalBytes
            pendingWriteText = null
            pendingWriteTotalBytes = 0
            mainHandler.post { listener.onMessageSent(sent, totalLen, true, status) }
        }
    }

    fun register() {
        if (receiverRegistered) return
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(bondReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(bondReceiver, filter)
        }
        receiverRegistered = true
    }

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    fun isChannelReady(): Boolean = isChannelReady

    fun startScan() {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            log("蓝牙未开启，请先打开手机系统蓝牙")
            return
        }
        if (isScanning) {
            log("已在扫描中...")
            return
        }
        val scanner = btAdapter.bluetoothLeScanner
        if (scanner == null) {
            log("无法获取 BluetoothLeScanner")
            return
        }
        discoveredMap.clear()
        mainHandler.post { listener.onDevicesUpdated(emptyList()) }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, scanCallback)
        isScanning = true
        log("开始扫描 0xFFF0 广播设备...")
        notifyState("扫描中...", currentDevice)
    }

    fun stopScan() {
        if (!isScanning) return
        adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        isScanning = false
        log("已停止 BLE 扫描")
        if (!isChannelReady) {
            notifyState("已停止扫描", currentDevice)
        }
    }

    fun connectOrPair(device: BluetoothDevice) {
        stopScan()
        currentDevice = device
        val bondState = device.bondState
        if (bondState == BluetoothDevice.BOND_BONDED) {
            log("目标设备已配对 (BOND_BONDED)，免确认直接建连: ${device.name ?: device.address}")
        } else {
            log("目标设备未配对 (${bondStateName(bondState)})，先建立 BLE 连接再触发系统配对: ${device.name ?: device.address}")
        }
        mainHandler.postDelayed({ connectGattInternal(device) }, 200)
    }

    fun reconnectLastBonded(): Boolean {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            log("蓝牙未开启，无法重连")
            return false
        }
        val lastAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        val lastName = prefs.getString(BleConstants.KEY_LAST_NAME, null)
        val bonded = btAdapter.bondedDevices?.toList().orEmpty()

        val matched = bonded.firstOrNull { lastAddr != null && it.address.equals(lastAddr, ignoreCase = true) }
            ?: bonded.firstOrNull { lastName != null && it.name == lastName }
            ?: currentDevice?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }

        if (matched == null) {
            log("系统已配对列表中未找到历史目标设备（已配对数=${bonded.size}），请先扫描并配对")
            return false
        }
        log("命中已配对设备: ${matched.name ?: "(未命名)"} (${matched.address})，发起免确认重连...")
        connectOrPair(matched)
        return true
    }

    /**
     * 静默自动建连（幂等）：供保活服务启动后调用。
     * 若通道已就绪或已有活跃/挂起中的 GATT 对象，则不做任何打断；
     * 否则查找系统已配对列表中的历史目标设备，以 autoConnect=true 挂起静默建连。
     */
    fun reconnectLastBondedSilent(): Boolean {
        if (isChannelReady || gatt != null) {
            return true
        }
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            log("[静默建连] 蓝牙未开启，跳过自动建连")
            return false
        }
        val matched = findLastBondedDevice(btAdapter)
        if (matched == null) {
            log("[静默建连] 未找到历史已配对目标设备，等待用户首次配对")
            return false
        }
        currentDevice = matched
        log("[静默建连] 命中已配对设备: ${matched.name ?: "(未命名)"} (${matched.address})，挂起 autoConnect=true 静默建连")
        connectGattInternal(matched, autoConnect = true)
        return true
    }

    /**
     * 串行建连并投送：
     * - 通道已就绪：直接发送；
     * - 通道未就绪：暂存待发文本并立即直连 (autoConnect=false)，通道就绪后自动补发；
     *   若超时仍未就绪，回调 STATUS_CONNECT_TIMEOUT 并退回后台 autoConnect=true 等待。
     * @return true 表示已受理（结果将通过 onMessageSent 异步回调）；false 表示前置条件不满足（蓝牙未开或无绑定设备）
     */
    fun sendTextOrConnectAndSend(text: String, connectTimeoutMs: Long = 5000L): Boolean {
        if (isChannelReady && gatt != null && textCharacteristic != null) {
            return sendText(text)
        }
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            log("[串行投送] 蓝牙未开启，无法建连投送")
            return false
        }
        val matched = findLastBondedDevice(btAdapter)
        if (matched == null) {
            log("[串行投送] 未找到历史已配对电脑，请先在主界面配对")
            return false
        }
        cancelQueuedSend()
        queuedSendText = text
        currentDevice = matched
        val payloadBytes = text.toByteArray(Charsets.UTF_8).size
        val timeoutTask = Runnable {
            val expired = queuedSendText ?: return@Runnable
            queuedSendText = null
            queuedSendTimeoutRunnable = null
            log("[串行投送] 直连超时 (${connectTimeoutMs}ms)，放弃本次投送并退回后台 autoConnect=true")
            mainHandler.post { listener.onMessageSent(expired, payloadBytes, false, STATUS_CONNECT_TIMEOUT) }
            if (!isChannelReady && !userInitiatedDisconnect && adapter?.isEnabled == true) {
                connectGattInternal(matched, autoConnect = true)
            }
        }
        queuedSendTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, connectTimeoutMs)

        log("[串行投送] 通道未就绪，暂存剪贴板 ($payloadBytes B) 并发起立即直连 (autoConnect=false)...")
        connectGattInternal(matched, autoConnect = false)
        return true
    }

    private fun findLastBondedDevice(btAdapter: BluetoothAdapter): BluetoothDevice? {
        val lastAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        val lastName = prefs.getString(BleConstants.KEY_LAST_NAME, null)
        val bonded = btAdapter.bondedDevices?.toList().orEmpty()
        return bonded.firstOrNull { lastAddr != null && it.address.equals(lastAddr, ignoreCase = true) }
            ?: bonded.firstOrNull { lastName != null && it.name == lastName }
            ?: currentDevice?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }
    }

    private fun flushQueuedSendIfAny() {
        val pending = queuedSendText ?: return
        cancelQueuedSend()
        val byteLen = pending.toByteArray(Charsets.UTF_8).size
        log("[串行投送] 通道已就绪，自动补发暂存剪贴板 ($byteLen B)...")
        val ok = sendText(pending)
        if (!ok) {
            mainHandler.post { listener.onMessageSent(pending, byteLen, false, -1) }
        }
    }

    private fun cancelQueuedSend() {
        queuedSendTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        queuedSendTimeoutRunnable = null
        queuedSendText = null
    }

    fun sendText(text: String): Boolean {
        val g = gatt
        val ch = textCharacteristic
        if (g == null || ch == null || !isChannelReady) {
            log("通道未就绪，请先连接并完成服务发现")
            return false
        }
        val payload = text.toByteArray(Charsets.UTF_8)
        // Android 13+ BluetoothGatt.writeCharacteristic 硬性限制单次写入 <= 512 B
        val maxChunk = minOf(currentMtu - 3, 512).coerceAtLeast(20)
        writeQueue.clear()
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + maxChunk, payload.size)
            writeQueue.addLast(payload.copyOfRange(offset, end))
            offset = end
        }
        val chunkCount = writeQueue.size
        if (chunkCount > 1) {
            log("文本共 ${payload.size} B，超过单包上限 ($maxChunk B)，自动分 $chunkCount 片连续发送...")
        }
        pendingWriteText = text
        pendingWriteTotalBytes = payload.size
        val firstChunk = writeQueue.removeFirst()
        val ok = writeCharacteristicCompat(g, ch, firstChunk)
        if (!ok) {
            pendingWriteText = null
            pendingWriteTotalBytes = 0
            writeQueue.clear()
            log("发起写入失败 (writeCharacteristic 返回 false)")
        }
        return ok
    }

    fun disconnect() {
        stopScan()
        cancelPendingReconnect()
        cancelQueuedSend()
        userInitiatedDisconnect = true
        pendingBondDevice = null
        val wasAutoWaiting = isAutoReconnecting
        isAutoReconnecting = false
        isChannelReady = false
        textCharacteristic = null
        val g = gatt
        if (g != null) {
            if (wasAutoWaiting) {
                log("已手动取消自动回连等待")
            } else {
                log("主动断开 BLE 连接（不触发自动回连）...")
            }
            g.disconnect()
            g.close()
            gatt = null
            notifyState("已手动断开", currentDevice)
        } else {
            log("当前无活跃连接")
        }
    }

    fun release() {
        disconnect()
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(bondReceiver)
            } catch (_: IllegalArgumentException) {
            }
            receiverRegistered = false
        }
    }

    private fun scheduleAutoReconnect(device: BluetoothDevice, delayMs: Long) {
        cancelPendingReconnect()
        val runnable = Runnable {
            pendingReconnectRunnable = null
            if (userInitiatedDisconnect) return@Runnable
            if (adapter?.isEnabled != true) {
                log("蓝牙未开启，暂停自动回连")
                notifyState("蓝牙已关闭", device)
                return@Runnable
            }
            connectGattInternal(device, autoConnect = true)
        }
        pendingReconnectRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingReconnect() {
        pendingReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReconnectRunnable = null
    }

    private fun connectGattInternal(device: BluetoothDevice, autoConnect: Boolean = false) {
        cancelPendingReconnect()
        gatt?.let {
            it.disconnect()
            it.close()
            gatt = null
        }
        userInitiatedDisconnect = false
        isAutoReconnecting = autoConnect
        isChannelReady = false
        textCharacteristic = null
        currentMtu = 23
        if (autoConnect) {
            log("已挂起系统底层自动回连 (autoConnect=true)，等待 ${device.name ?: device.address} 回到信号范围...")
            notifyState("等待靠近自动回连...", device)
        } else {
            notifyState("连接中...", device)
        }
        gatt = device.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun enableNotifications(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(BleConstants.CCCD_UUID)
        if (cccd == null) {
            log("未找到 CCCD (0x2902)，跳过订阅写入，通道标记为就绪")
            isChannelReady = true
            notifyState("已就绪（可双向收发）", g.device)
            flushQueuedSendIfAny()
            return
        }
        val ok = writeDescriptorCompat(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        if (!ok) {
            log("写入 CCCD 失败，尝试继续使用写通道")
            isChannelReady = true
            notifyState("已就绪（Notify 订阅异常）", g.device)
            flushQueuedSendIfAny()
        }
    }

    private fun handleIncomingBytes(bytes: ByteArray) {
        val text = bytes.toString(Charsets.UTF_8)
        mainHandler.post { listener.onMessageReceived(text, bytes.size) }
    }

    private fun writeDescriptorCompat(
        g: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(descriptor)
        }
    }

    private fun writeCharacteristicCompat(
        g: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        value: ByteArray,
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(
                ch,
                value,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            ch.value = value
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    private fun saveLastBonded(device: BluetoothDevice) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            prefs.edit()
                .putString(BleConstants.KEY_LAST_ADDRESS, device.address)
                .putString(BleConstants.KEY_LAST_NAME, device.name)
                .apply()
        }
    }

    private fun updateDeviceBondInList(address: String, newBondState: Int) {
        val old = discoveredMap[address] ?: return
        discoveredMap[address] = old.copy(bondState = newBondState)
        mainHandler.post { listener.onDevicesUpdated(discoveredMap.values.toList()) }
    }

    private fun notifyState(stateText: String, device: BluetoothDevice?) {
        val devName = device?.name ?: prefs.getString(BleConstants.KEY_LAST_NAME, null)
        val devAddr = device?.address ?: prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        val bond = device?.bondState
        val mtuVal = if (currentMtu > 23) currentMtu else null
        mainHandler.post { listener.onStateChanged(stateText, devName, devAddr, bond, mtuVal) }
    }

    private fun log(msg: String) {
        mainHandler.post { listener.onLog(msg) }
    }

    companion object {
        const val STATUS_CONNECT_TIMEOUT = -100

        fun bondStateName(state: Int?): String = when (state) {
            BluetoothDevice.BOND_BONDED -> "已配对(BONDED)"
            BluetoothDevice.BOND_BONDING -> "配对中(BONDING)"
            BluetoothDevice.BOND_NONE -> "未配对(NONE)"
            else -> "-"
        }
    }
}
