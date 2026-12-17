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
import android.os.SystemClock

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
    private val discoveredLastSeenMs = HashMap<String, Long>()
    private var scanPruneRunnable: Runnable? = null
    private var isScanning = false
    private var gatt: BluetoothGatt? = null
    private var textCharacteristic: BluetoothGattCharacteristic? = null
    private var currentDevice: BluetoothDevice? = null
    private var pendingBondDevice: BluetoothDevice? = null

    private var pendingWriteText: String? = null
    private var pendingWriteTotalBytes: Int = 0
    private val writeQueue = ArrayDeque<ByteArray>()
    private var queuedNextWriteText: String? = null

    private var currentMtu: Int = 23
    private var isChannelReady = false
    private var isInitializing = false
    private var hasStartedServiceDiscovery = false
    private var serviceDiscoverRetries = 0
    private var cccdWriteRetries = 0

    private var receiverRegistered = false
    private var userInitiatedDisconnect = false
    private var isAutoReconnecting = false

    private var pendingReconnectRunnable: Runnable? = null
    private var pendingConnectOrPairRunnable: Runnable? = null
    private var mtuTimeoutRunnable: Runnable? = null
    private var serviceDiscoverTimeoutRunnable: Runnable? = null
    private var initRetryRunnable: Runnable? = null
    private var btOnReconnectRunnable: Runnable? = null

    private var queuedSendText: String? = null
    private var queuedSendTimeoutRunnable: Runnable? = null

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_TURNING_OFF,
                BluetoothAdapter.STATE_OFF,
                -> {
                    cancelBtOnReconnect()
                    val label = if (state == BluetoothAdapter.STATE_TURNING_OFF) "STATE_TURNING_OFF" else "STATE_OFF"
                    if (gatt != null || isScanning || pendingReconnectRunnable != null || queuedSendText != null || isWriteInFlight()) {
                        log("[蓝牙状态] 检测到系统蓝牙关闭 ($label)，主动清理旧 GATT 与挂起任务")
                    }
                    stopScan()
                    failInFlightWriteIfAny(STATUS_BLUETOOTH_OFF)
                    cancelQueuedSendAndNotify(STATUS_BLUETOOTH_OFF)
                    closeGattSafely()
                    notifyState("蓝牙已关闭", currentDevice)
                }
                BluetoothAdapter.STATE_ON -> {
                    log("[蓝牙状态] 检测到系统蓝牙已开启 (STATE_ON)")
                    if (userInitiatedDisconnect) {
                        log("[蓝牙状态] 此前为手动断开，不自动重建连接")
                        return
                    }
                    cancelBtOnReconnect()
                    val task = Runnable {
                        btOnReconnectRunnable = null
                        if (!userInitiatedDisconnect && adapter?.isEnabled == true) {
                            log("[蓝牙状态] 蓝牙已就绪，重建 GATT 客户端登记并恢复静默回连...")
                            reconnectLastBondedSilent()
                        }
                    }
                    btOnReconnectRunnable = task
                    mainHandler.postDelayed(task, BT_ON_RECONNECT_DELAY_MS)
                }
            }
        }
    }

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
            if (!matchesTrackedDevice(device)) return

            log("配对状态变化: ${device.name ?: device.address} | ${bondStateName(prevState)} -> ${bondStateName(state)}")
            updateDeviceBondInList(device.address, state)

            when (state) {
                BluetoothDevice.BOND_BONDING -> {
                    notifyState("配对中（请在系统弹窗确认）", device)
                }
                BluetoothDevice.BOND_BONDED -> {
                    saveLastBonded(device)
                    currentDevice = device
                    pendingBondDevice = null
                    val activeGatt = gatt
                    val ch = textCharacteristic
                    if (activeGatt != null && ch != null && !isChannelReady) {
                        log("系统配对完成 (BOND_BONDED)，继续开启 Notify 订阅...")
                        cccdWriteRetries = 0
                        enableNotifications(activeGatt, ch)
                    } else if (activeGatt != null && ch == null) {
                        if (isInitializing) {
                            log("系统配对完成 (BOND_BONDED)，等待当前 L4 初始化完成...")
                        } else {
                            log("系统配对完成 (BOND_BONDED)，继续推进 L4 服务发现与订阅...")
                            startL4Initialization(activeGatt, fromAuto = false)
                        }
                    } else if (activeGatt == null) {
                        log("系统配对完成 (BOND_BONDED)，自动发起 GATT 建连...")
                        connectGattInternal(device)
                    } else {
                        notifyState("已就绪（可双向收发）", device)
                    }
                }
                BluetoothDevice.BOND_NONE -> {
                    if (prevState == BluetoothDevice.BOND_BONDED) {
                        val isActiveTarget = gatt?.device?.address.equals(device.address, ignoreCase = true) ||
                            currentDevice?.address.equals(device.address, ignoreCase = true) ||
                            pendingBondDevice?.address.equals(device.address, ignoreCase = true)
                        if (pendingBondDevice?.address.equals(device.address, ignoreCase = true)) {
                            pendingBondDevice = null
                        }
                        log("检测到目标设备已在系统层取消配对 (BOND_BONDED -> BOND_NONE)，清理该设备记录: ${device.name ?: device.address}")
                        removeSavedBondedRecord(device.address)
                        if (isActiveTarget) {
                            failInFlightWriteIfAny(STATUS_UNBONDED)
                            cancelQueuedSendAndNotify(STATUS_UNBONDED)
                            closeGattSafely()
                            notifyState("已取消配对，请重新配对", device)
                        } else {
                            // 非当前连接设备被系统取消配对，不打断当前活跃连接，仅刷新 UI 列表
                            notifyState(
                                if (isChannelReady) "已就绪（可双向收发）" else "未连接",
                                currentDevice,
                            )
                        }
                    } else if (prevState == BluetoothDevice.BOND_BONDING) {
                        pendingBondDevice = null
                        log("系统配对失败或被取消，关闭残留物理连接")
                        closeGattSafely()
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
            val seenAt = SystemClock.uptimeMillis()
            val updateTask = Runnable {
                if (!isScanning) return@Runnable
                val isNew = !discoveredMap.containsKey(device.address)
                discoveredMap[device.address] = entry
                discoveredLastSeenMs[device.address] = seenAt
                if (isNew) {
                    log("发现目标设备: $name (${device.address}) | RSSI=${result.rssi} dBm | ${bondStateName(device.bondState)} | Data=$hex")
                }
                listener.onDevicesUpdated(discoveredMap.values.toList())
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                updateTask.run()
            } else {
                mainHandler.post(updateTask)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            cancelScanPrune()
            log("BLE 扫描失败, errorCode=$errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (g !== gatt) {
                    log("[旧回调隔离] 忽略过期的 onConnectionStateChange (status=$status, newState=$newState)")
                    closeDetachedGattSafely(g)
                    return@post
                }
                val dev = g.device
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val wasAutoWaiting = isAutoReconnecting
                    val failStatus = if (status != BluetoothGatt.GATT_SUCCESS) status else STATUS_ERROR_DEVICE_NOT_CONNECTED
                    failInFlightWriteIfAny(failStatus)
                    closeGattSafely()

                    if (userInitiatedDisconnect) {
                        log("BLE 连接已手动断开 (${dev.name ?: dev.address})")
                        notifyState("已手动断开", dev)
                        return@post
                    }

                    // P3: 蓝牙关闭瞬间 device.bondState 会默认返回 BOND_NONE，必须先判蓝牙开关
                    if (adapter?.isEnabled != true) {
                        log("检测到蓝牙已关闭导致断连 (status=$status)，已清理旧连接，等待蓝牙重新开启后恢复")
                        cancelQueuedSendAndNotify(STATUS_BLUETOOTH_OFF)
                        notifyState("蓝牙已关闭", dev)
                        return@post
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
                    return@post
                }

                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (isChannelReady || isInitializing) {
                        log("[防重入] 忽略重复的 STATE_CONNECTED 回调 (isChannelReady=$isChannelReady, isInitializing=$isInitializing)")
                        return@post
                    }
                    val fromAuto = isAutoReconnecting
                    isAutoReconnecting = false
                    currentDevice = dev
                    startL4Initialization(g, fromAuto)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            mainHandler.post {
                if (g !== gatt) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                cancelMtuTimeout()
                currentMtu = mtu
                log("MTU 协商完成: MTU=$mtu B (单包最大载荷=${mtu - 3} B, status=$status)")
                if (hasStartedServiceDiscovery || isChannelReady) {
                    log("服务发现已提前启动或通道已就绪，仅更新 MTU=$mtu B")
                    return@post
                }
                proceedToDiscoverServices(g)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (g !== gatt) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                cancelServiceDiscoverTimeout()
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    handleServiceDiscoveryFailure(g, "onServicesDiscovered status=$status")
                    return@post
                }
                serviceDiscoverRetries = 0
                val service = g.getService(BleConstants.SERVICE_UUID)
                if (service == null) {
                    isInitializing = false
                    textCharacteristic = null
                    log("未找到目标服务 0xFFF0（共发现 ${g.services.size} 个服务）")
                    notifyState("未找到 0xFFF0 服务", g.device)
                    return@post
                }
                val ch = service.getCharacteristic(BleConstants.CHAR_UUID)
                if (ch == null) {
                    isInitializing = false
                    textCharacteristic = null
                    log("找到 0xFFF0 服务，但缺少特征 0xFFF1")
                    notifyState("缺少 0xFFF1 特征", g.device)
                    return@post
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
                        cccdWriteRetries = 0
                        enableNotifications(g, ch)
                    } else {
                        isInitializing = false
                    }
                    return@post
                }

                log("已发现 0xFFF0 / 0xFFF1，设备已配对 (BOND_BONDED)，免确认直接开启 Notify 订阅...")
                cccdWriteRetries = 0
                enableNotifications(g, ch)
            }
        }

        override fun onServiceChanged(g: BluetoothGatt) {
            mainHandler.post {
                if (g !== gatt) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                log("[服务变更] 收到对端 onServiceChanged，不断物理链路重新发现服务并恢复 Notify 订阅...")
                cancelL4Timers()
                isChannelReady = false
                textCharacteristic = null
                isInitializing = true
                hasStartedServiceDiscovery = false
                serviceDiscoverRetries = 0
                cccdWriteRetries = 0
                notifyState("对端服务变更，正在重新发现服务...", g.device)
                proceedToDiscoverServices(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            mainHandler.post {
                if (g !== gatt) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                if (descriptor.uuid != BleConstants.CCCD_UUID) return@post

                if (status == BluetoothGatt.GATT_SUCCESS) {
                    isInitializing = false
                    isChannelReady = true
                    cccdWriteRetries = 0
                    saveLastBonded(g.device)
                    log("Notify 订阅成功 (0x2902)，双向文本通道已就绪！")
                    notifyState("已就绪（可双向收发）", g.device)
                    flushQueuedSendIfAny()
                    return@post
                }

                val isBonded = g.device.bondState == BluetoothDevice.BOND_BONDED
                if (isBonded && status in AUTH_DESYNC_STATUS_CODES) {
                    isInitializing = false
                    log("Notify 订阅鉴权/加密失败 (status=$status)，疑似双端配对密钥失步，停止重试，请检查并重新配对")
                    notifyState("配对密钥失步 (status=$status)，请重新配对", g.device)
                    return@post
                }

                if (isBonded) {
                    if (cccdWriteRetries < MAX_INIT_RETRIES) {
                        cccdWriteRetries++
                        log("Notify 订阅异步失败 (status=$status)，${INIT_RETRY_DELAY_MS}ms 后第 $cccdWriteRetries/$MAX_INIT_RETRIES 次重试...")
                        scheduleInitRetry {
                            val ch = textCharacteristic
                            if (g === gatt && ch != null && !isChannelReady) {
                                enableNotifications(g, ch)
                            }
                        }
                    } else {
                        log("Notify 订阅连续失败 (status=$status)，销毁当前连接并回落自动重连")
                        notifyState("订阅失败 (status=$status)，准备重连...", g.device)
                        resetBrokenGattAndFallback(g)
                    }
                } else {
                    isInitializing = false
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
            if (characteristic.uuid != BleConstants.CHAR_UUID) return
            val copied = value.copyOf()
            mainHandler.post {
                if (g !== gatt) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                handleIncomingBytes(copied)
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
                val copied = characteristic.value?.copyOf() ?: return
                mainHandler.post {
                    if (g !== gatt) {
                        closeDetachedGattSafely(g)
                        return@post
                    }
                    handleIncomingBytes(copied)
                }
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            mainHandler.post {
                if (g !== gatt) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                if (characteristic.uuid != BleConstants.CHAR_UUID) return@post

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val failedText = pendingWriteText ?: ""
                    val totalLen = pendingWriteTotalBytes
                    pendingWriteText = null
                    pendingWriteTotalBytes = 0
                    writeQueue.clear()
                    listener.onMessageSent(failedText, totalLen, false, status)
                    flushQueuedNextWriteIfAny()
                    return@post
                }

                if (writeQueue.isNotEmpty()) {
                    val nextChunk = writeQueue.removeFirst()
                    val writeStatus = writeCharacteristicCompat(g, characteristic, nextChunk)
                    if (writeStatus != STATUS_SUCCESS) {
                        val failedText = pendingWriteText ?: ""
                        val totalLen = pendingWriteTotalBytes
                        pendingWriteText = null
                        pendingWriteTotalBytes = 0
                        writeQueue.clear()
                        log("续片写入失败 (status=$writeStatus/${writeStatusName(writeStatus)})")
                        listener.onMessageSent(failedText, totalLen, false, writeStatus)
                        if (isBrokenLinkWriteStatus(writeStatus)) {
                            failQueuedNextWriteIfAny(writeStatus)
                            resetBrokenGattAndFallback(g)
                        } else {
                            flushQueuedNextWriteIfAny()
                        }
                    }
                    return@post
                }

                val sent = pendingWriteText ?: ""
                val totalLen = pendingWriteTotalBytes
                pendingWriteText = null
                pendingWriteTotalBytes = 0
                listener.onMessageSent(sent, totalLen, true, status)
                flushQueuedNextWriteIfAny()
            }
        }
    }

    fun register() {
        if (receiverRegistered) return
        val bondFilter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        val btStateFilter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(bondReceiver, bondFilter, Context.RECEIVER_EXPORTED)
            context.registerReceiver(bluetoothStateReceiver, btStateFilter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(bondReceiver, bondFilter)
            context.registerReceiver(bluetoothStateReceiver, btStateFilter)
        }
        receiverRegistered = true
    }

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    fun getSavedDevices(): List<SavedDevice> = SavedDeviceStore.loadAll(prefs)

    fun isDeviceSaved(address: String): Boolean = SavedDeviceStore.contains(prefs, address)

    fun getActiveSavedAddress(): String? = SavedDeviceStore.getActiveAddress(prefs)

    /**
     * 切换到应用已保存列表中的指定设备并建连：
     * - 若该设备当前已就绪，保持连接不变；
     * - 否则切换活跃目标并断开旧设备连接，向新设备发起建连/配对。
     */
    fun connectSavedDevice(address: String): Boolean {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            log("蓝牙未开启，无法切换并连接设备")
            return false
        }
        val saved = SavedDeviceStore.loadAll(prefs)
            .firstOrNull { it.address.equals(address, ignoreCase = true) }
        if (isChannelReady() && gatt?.device?.address.equals(address, ignoreCase = true)) {
            SavedDeviceStore.upsert(prefs, address, gatt?.device?.name ?: saved?.name, makeActive = true)
            log("目标设备已就绪，无需重复连接: ${saved?.name ?: address}")
            return true
        }
        val bonded = btAdapter.bondedDevices?.toList().orEmpty()
        val matched = bonded.firstOrNull { it.address.equals(address, ignoreCase = true) }
            ?: saved?.let { s -> bonded.firstOrNull { it.name == s.name } }
            ?: try {
                btAdapter.getRemoteDevice(address)
            } catch (_: IllegalArgumentException) {
                null
            }
        if (matched == null) {
            log("无法解析目标设备地址: $address")
            return false
        }
        SavedDeviceStore.upsert(prefs, matched.address, matched.name ?: saved?.name, makeActive = true)
        log("切换目标设备: ${matched.name ?: saved?.name ?: matched.address} (${matched.address})，发起连接...")
        connectOrPair(matched)
        return true
    }

    /**
     * 仅从应用维护的「已配对设备」列表中移除记录（不影响 Android 系统蓝牙配对表）；
     * 若移除的是当前活跃设备，同步断开其 GATT 连接。
     */
    fun removeSavedDevice(address: String) {
        val wasActive = currentDevice?.address.equals(address, ignoreCase = true) ||
            gatt?.device?.address.equals(address, ignoreCase = true)
        SavedDeviceStore.remove(prefs, address)
        log("已从应用已配对列表中移除设备: $address")
        if (wasActive) {
            stopScan()
            cancelBtOnReconnect()
            cancelQueuedSend()
            userInitiatedDisconnect = true
            pendingBondDevice = null
            closeGattSafely()
            currentDevice = null
            notifyState("未连接", null)
        } else {
            notifyState(
                if (isChannelReady) "已就绪（可双向收发）" else "未连接",
                currentDevice,
            )
        }
    }

    fun isChannelReady(): Boolean {
        val g = gatt ?: return false
        return isChannelReady && textCharacteristic != null && isPhysicallyConnected(g.device)
    }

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
        discoveredLastSeenMs.clear()
        mainHandler.post { listener.onDevicesUpdated(emptyList()) }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, scanCallback)
        isScanning = true
        scheduleScanPrune()
        log("开始扫描 0xFFF0 广播设备...")
    }

    fun stopScan() {
        cancelScanPrune()
        if (!isScanning) return
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        isScanning = false
        log("已停止 BLE 扫描")
    }

    private fun scheduleScanPrune() {
        cancelScanPrune()
        val task = object : Runnable {
            override fun run() {
                if (!isScanning) {
                    scanPruneRunnable = null
                    return
                }
                val now = SystemClock.uptimeMillis()
                val removedNames = mutableListOf<String>()
                val iterator = discoveredMap.entries.iterator()
                while (iterator.hasNext()) {
                    val (addr, dev) = iterator.next()
                    val lastSeen = discoveredLastSeenMs[addr] ?: 0L
                    if (now - lastSeen >= SCAN_STALE_TIMEOUT_MS) {
                        iterator.remove()
                        discoveredLastSeenMs.remove(addr)
                        removedNames.add("${dev.name} ($addr)")
                    }
                }
                if (removedNames.isNotEmpty()) {
                    log("扫描列表移除超时未广播设备: ${removedNames.joinToString()}")
                    listener.onDevicesUpdated(discoveredMap.values.toList())
                }
                if (isScanning) {
                    mainHandler.postDelayed(this, SCAN_PRUNE_CHECK_MS)
                }
            }
        }
        scanPruneRunnable = task
        mainHandler.postDelayed(task, SCAN_PRUNE_CHECK_MS)
    }

    private fun cancelScanPrune() {
        scanPruneRunnable?.let { mainHandler.removeCallbacks(it) }
        scanPruneRunnable = null
    }

    fun connectOrPair(device: BluetoothDevice) {
        stopScan()
        cancelPendingConnectOrPair()
        userInitiatedDisconnect = false
        currentDevice = device
        val bondState = device.bondState
        if (bondState == BluetoothDevice.BOND_BONDED) {
            log("目标设备已配对 (BOND_BONDED)，免确认直接建连: ${device.name ?: device.address}")
        } else {
            log("目标设备未配对 (${bondStateName(bondState)})，先建立 BLE 连接再触发系统配对: ${device.name ?: device.address}")
        }
        val task = Runnable {
            pendingConnectOrPairRunnable = null
            if (!userInitiatedDisconnect) {
                connectGattInternal(device)
            }
        }
        pendingConnectOrPairRunnable = task
        mainHandler.postDelayed(task, 200L)
    }

    fun reconnectLastBonded(): Boolean {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            log("蓝牙未开启，无法重连")
            return false
        }
        val matched = findLastBondedDevice(btAdapter)
        if (matched == null) {
            val bondedCount = btAdapter.bondedDevices?.size ?: 0
            log("系统已配对列表中未找到历史目标设备（已配对数=$bondedCount），请先扫描并配对")
            return false
        }
        log("命中已配对设备: ${matched.name ?: "(未命名)"} (${matched.address})，发起免确认重连...")
        connectOrPair(matched)
        return true
    }

    /**
     * 静默自动建连（幂等）：供保活服务启动后与蓝牙重开后调用。
     * 若通道真实就绪或已有活跃/挂起中的 GATT 对象，则不做打断；
     * 若检测到假就绪则先清理旧对象，再挂起 autoConnect=true 静默建连。
     */
    fun reconnectLastBondedSilent(): Boolean {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            log("[静默建连] 蓝牙未开启，跳过自动建连")
            return false
        }
        val activeGatt = gatt
        if (activeGatt != null) {
            if (isChannelReady && !isPhysicallyConnected(activeGatt.device)) {
                log("[静默建连] 检测到假就绪（系统连接态非 STATE_CONNECTED），清理脏连接并重建")
                failInFlightWriteIfAny(STATUS_ERROR_DEVICE_NOT_CONNECTED)
                closeGattSafely()
            } else {
                return true
            }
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
     * - 通道已就绪：走双保险校验并直接发送（或在途排队续发）；若拦截到假就绪则清脏并无缝转入直连补发；
     * - 物理链路已连但未就绪：复用物理链路等待/重启 L4 初始化，不强拆连接；
     * - 通道未连接：暂存待发文本并发起 5 秒直连 (autoConnect=false)，超时退回后台 autoConnect=true。
     */
    fun sendTextOrConnectAndSend(text: String, connectTimeoutMs: Long = 5000L): Boolean {
        if (isChannelReady && gatt != null && textCharacteristic != null) {
            val status = sendTextWithResult(text)
            if (status == STATUS_SUCCESS) return true
            if (!isBrokenLinkWriteStatus(status)) {
                val byteLen = text.toByteArray(Charsets.UTF_8).size
                mainHandler.post { listener.onMessageSent(text, byteLen, false, status) }
                return true
            }
            log("[串行投送] 拦截到假就绪断链 (status=$status/${writeStatusName(status)})，自动转入直连补发...")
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
            log("[串行投送] 直连/初始化超时 (${connectTimeoutMs}ms)，放弃本次投送并退回后台 autoConnect=true")
            mainHandler.post { listener.onMessageSent(expired, payloadBytes, false, STATUS_CONNECT_TIMEOUT) }
            if (!isChannelReady && !userInitiatedDisconnect && adapter?.isEnabled == true) {
                val activeGatt = gatt
                if (activeGatt == null || (!isPhysicallyConnected(activeGatt.device) && !isAutoReconnecting)) {
                    connectGattInternal(matched, autoConnect = true)
                }
            }
        }
        queuedSendTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, connectTimeoutMs)

        val activeGatt = gatt
        if (activeGatt != null &&
            activeGatt.device.address.equals(matched.address, ignoreCase = true) &&
            isPhysicallyConnected(activeGatt.device)
        ) {
            if (isInitializing) {
                log("[串行投送] 物理链路已连且正在初始化，暂存剪贴板 ($payloadBytes B) 等待通道就绪补发...")
            } else {
                log("[串行投送] 物理链路已连但未就绪，复用当前链路重启 L4 初始化并等待补发 ($payloadBytes B)...")
                startL4Initialization(activeGatt, fromAuto = false)
            }
            return true
        }

        log("[串行投送] 通道未就绪，暂存剪贴板 ($payloadBytes B) 并发起立即直连 (autoConnect=false)...")
        connectGattInternal(matched, autoConnect = false)
        return true
    }

    fun sendText(text: String): Boolean {
        val status = sendTextWithResult(text)
        if (status == STATUS_SUCCESS) return true
        if (isBrokenLinkWriteStatus(status)) {
            val btAdapter = adapter
            if (!userInitiatedDisconnect && btAdapter != null && btAdapter.isEnabled) {
                findLastBondedDevice(btAdapter)?.let { scheduleAutoReconnect(it, 1000L) }
            }
        }
        return false
    }

    fun disconnect() {
        stopScan()
        cancelBtOnReconnect()
        cancelQueuedSend()
        userInitiatedDisconnect = true
        pendingBondDevice = null
        val wasAutoWaiting = isAutoReconnecting
        val hadGatt = gatt != null
        closeGattSafely()
        if (hadGatt) {
            if (wasAutoWaiting) {
                log("已手动取消自动回连等待")
            } else {
                log("主动断开 BLE 连接（不触发自动回连）...")
            }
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
            try {
                context.unregisterReceiver(bluetoothStateReceiver)
            } catch (_: IllegalArgumentException) {
            }
            receiverRegistered = false
        }
    }

    private fun startL4Initialization(g: BluetoothGatt, fromAuto: Boolean) {
        if (g !== gatt) return
        cancelL4Timers()
        isInitializing = true
        isChannelReady = false
        hasStartedServiceDiscovery = false
        serviceDiscoverRetries = 0
        cccdWriteRetries = 0

        val dev = g.device
        if (fromAuto) {
            log("[自动回连成功] 链路层已重新建连 (${dev.name ?: dev.address})，正在恢复 MTU 与 GATT 文本通道...")
        } else {
            log("链路层已建连 (${dev.name ?: dev.address})，请求 MTU=${BleConstants.REQUESTED_MTU}...")
        }
        notifyState("已建连，正在协商 MTU...", dev)

        val requested = try {
            g.requestMtu(BleConstants.REQUESTED_MTU)
        } catch (e: RuntimeException) {
            log("requestMtu 抛出异常(${e.javaClass.simpleName})，销毁连接并回落重连")
            resetBrokenGattAndFallback(g)
            return
        }

        if (!requested) {
            log("requestMtu 返回 false，直接发起 GATT 服务发现")
            proceedToDiscoverServices(g)
            return
        }

        val timeout = Runnable {
            mtuTimeoutRunnable = null
            if (g !== gatt || !isInitializing || hasStartedServiceDiscovery) return@Runnable
            log("MTU 协商超时 (${MTU_TIMEOUT_MS}ms)，跳过等待直接发起 GATT 服务发现")
            proceedToDiscoverServices(g)
        }
        mtuTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, MTU_TIMEOUT_MS)
    }

    private fun proceedToDiscoverServices(g: BluetoothGatt) {
        if (g !== gatt) return
        cancelMtuTimeout()
        cancelServiceDiscoverTimeout()
        cancelInitRetry()
        hasStartedServiceDiscovery = true
        notifyState("正在发现 GATT 服务...", g.device)

        val started = try {
            g.discoverServices()
        } catch (e: RuntimeException) {
            log("discoverServices 抛出异常(${e.javaClass.simpleName})，销毁连接并回落重连")
            resetBrokenGattAndFallback(g)
            return
        }

        if (!started) {
            handleServiceDiscoveryFailure(g, "discoverServices 返回 false")
            return
        }

        val timeout = Runnable {
            serviceDiscoverTimeoutRunnable = null
            if (g !== gatt || !isInitializing || isChannelReady) return@Runnable
            handleServiceDiscoveryFailure(g, "discoverServices 超时 (${SERVICE_DISCOVER_TIMEOUT_MS}ms)")
        }
        serviceDiscoverTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, SERVICE_DISCOVER_TIMEOUT_MS)
    }

    private fun handleServiceDiscoveryFailure(g: BluetoothGatt, reason: String) {
        if (g !== gatt) return
        if (serviceDiscoverRetries < MAX_INIT_RETRIES) {
            serviceDiscoverRetries++
            log("GATT 服务发现失败 ($reason)，${INIT_RETRY_DELAY_MS}ms 后第 $serviceDiscoverRetries/$MAX_INIT_RETRIES 次重试...")
            scheduleInitRetry {
                if (g === gatt && isInitializing && !isChannelReady) {
                    proceedToDiscoverServices(g)
                }
            }
        } else {
            log("GATT 服务发现连续失败 ($reason)，销毁当前连接并回落自动重连")
            notifyState("服务发现失败，准备重连...", g.device)
            resetBrokenGattAndFallback(g)
        }
    }

    private fun enableNotifications(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        if (g !== gatt) return
        isInitializing = true
        val notifOk = try {
            g.setCharacteristicNotification(ch, true)
        } catch (e: RuntimeException) {
            log("setCharacteristicNotification 异常(${e.javaClass.simpleName})，销毁连接并回落重连")
            resetBrokenGattAndFallback(g)
            return
        }
        if (!notifOk) {
            log("setCharacteristicNotification 返回 false，销毁连接并回落重连")
            resetBrokenGattAndFallback(g)
            return
        }

        val cccd = ch.getDescriptor(BleConstants.CCCD_UUID)
        if (cccd == null) {
            log("未找到 CCCD (0x2902)，跳过订阅写入，通道标记为就绪")
            isInitializing = false
            isChannelReady = true
            notifyState("已就绪（可双向收发）", g.device)
            flushQueuedSendIfAny()
            return
        }

        val status = writeDescriptorCompat(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        if (status != STATUS_SUCCESS) {
            // K70 真机 BluetoothGatt.writeDescriptor 同步失败不复位 mDeviceBusy，严禁复用旧 gatt
            log("写入 CCCD 同步失败 (status=$status/${writeStatusName(status)})，销毁当前 GATT 防 mDeviceBusy 锁死并回落重连")
            notifyState("订阅失败 (status=$status)，准备重连...", g.device)
            resetBrokenGattAndFallback(g)
        }
    }

    private fun sendTextWithResult(text: String): Int {
        val g = gatt
        val ch = textCharacteristic
        if (g == null || ch == null || !isChannelReady) {
            log("通道未就绪，请先连接并完成服务发现")
            return STATUS_NOT_READY
        }

        // 第一道防线：投送前检查系统连接态
        if (!isPhysicallyConnected(g.device)) {
            log("[假就绪拦截] 投送前检测到物理连接已断 (getConnectionState != STATE_CONNECTED)，清理脏连接")
            failInFlightWriteIfAny(STATUS_ERROR_DEVICE_NOT_CONNECTED)
            closeGattSafely()
            return STATUS_ERROR_DEVICE_NOT_CONNECTED
        }

        val payload = text.toByteArray(Charsets.UTF_8)

        // #10 多片并发写保护：当前有分片在途时绝不清空队列，暂存待当前消息发完后自动续发
        if (isWriteInFlight()) {
            queuedNextWriteText = text
            log("[并发写保护] 当前已有写入在途，保留在途分片队列并暂存新文本 (${payload.size} B) 待续发")
            return STATUS_SUCCESS
        }

        // Android 13+ BluetoothGatt.writeCharacteristic 硬性限制单次写入 <= 512 B
        val maxChunk = minOf(currentMtu - 3, 512).coerceAtLeast(20)
        writeQueue.clear()
        if (payload.isEmpty()) {
            writeQueue.addLast(ByteArray(0))
        } else {
            var offset = 0
            while (offset < payload.size) {
                val end = minOf(offset + maxChunk, payload.size)
                writeQueue.addLast(payload.copyOfRange(offset, end))
                offset = end
            }
        }
        val chunkCount = writeQueue.size
        if (chunkCount > 1) {
            log("文本共 ${payload.size} B，超过单包上限 ($maxChunk B)，自动分 $chunkCount 片连续发送...")
        }
        pendingWriteText = text
        pendingWriteTotalBytes = payload.size
        val firstChunk = writeQueue.removeFirst()
        val writeStatus = writeCharacteristicCompat(g, ch, firstChunk)
        if (writeStatus != STATUS_SUCCESS) {
            pendingWriteText = null
            pendingWriteTotalBytes = 0
            writeQueue.clear()
            log("发起写入失败 (writeCharacteristic 同步返回 status=$writeStatus/${writeStatusName(writeStatus)})")
            // 第二道防线：兜底全系统 getConnectionState 并集盲区与死 Binder
            if (isBrokenLinkWriteStatus(writeStatus)) {
                log("[假就绪拦截] 写入同步返回断链错误 (status=$writeStatus)，立即清理脏 GATT")
                closeGattSafely()
            }
        }
        return writeStatus
    }

    private fun resetBrokenGattAndFallback(g: BluetoothGatt) {
        val dev = g.device
        failInFlightWriteIfAny(STATUS_ERROR_DEVICE_NOT_CONNECTED)
        closeGattSafely()
        if (!userInitiatedDisconnect && adapter?.isEnabled == true && dev.bondState == BluetoothDevice.BOND_BONDED) {
            scheduleAutoReconnect(dev, 1000L)
        }
    }

    private fun closeGattSafely() {
        cancelPendingReconnect()
        cancelPendingConnectOrPair()
        cancelL4Timers()
        isChannelReady = false
        isInitializing = false
        hasStartedServiceDiscovery = false
        isAutoReconnecting = false
        textCharacteristic = null
        currentMtu = 23
        serviceDiscoverRetries = 0
        cccdWriteRetries = 0
        pendingWriteText = null
        pendingWriteTotalBytes = 0
        writeQueue.clear()
        queuedNextWriteText = null

        val oldGatt = gatt
        gatt = null
        if (oldGatt != null) {
            try {
                oldGatt.disconnect()
            } catch (_: Exception) {
            }
            try {
                oldGatt.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun closeDetachedGattSafely(detached: BluetoothGatt) {
        try {
            detached.close()
        } catch (_: Exception) {
        }
    }

    private fun connectGattInternal(device: BluetoothDevice, autoConnect: Boolean = false) {
        if (adapter?.isEnabled != true) {
            log("蓝牙未开启，取消发起 GATT 建连")
            notifyState("蓝牙已关闭", device)
            return
        }
        closeGattSafely()
        userInitiatedDisconnect = false
        isAutoReconnecting = autoConnect
        if (autoConnect) {
            log("已挂起系统底层自动回连 (autoConnect=true)，等待 ${device.name ?: device.address} 回到信号范围...")
            notifyState("等待靠近自动回连...", device)
        } else {
            notifyState("连接中...", device)
        }
        val newGatt = try {
            device.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: RuntimeException) {
            log("connectGatt 抛出异常(${e.javaClass.simpleName}): ${e.message}")
            null
        }
        if (newGatt == null) {
            isAutoReconnecting = false
            log("connectGatt 返回 null，无法建立 GATT 客户端登记")
            notifyState("连接建立失败", device)
            return
        }
        gatt = newGatt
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

    private fun scheduleInitRetry(action: () -> Unit) {
        cancelInitRetry()
        val runnable = Runnable {
            initRetryRunnable = null
            action()
        }
        initRetryRunnable = runnable
        mainHandler.postDelayed(runnable, INIT_RETRY_DELAY_MS)
    }

    private fun cancelL4Timers() {
        cancelMtuTimeout()
        cancelServiceDiscoverTimeout()
        cancelInitRetry()
    }

    private fun cancelMtuTimeout() {
        mtuTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        mtuTimeoutRunnable = null
    }

    private fun cancelServiceDiscoverTimeout() {
        serviceDiscoverTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        serviceDiscoverTimeoutRunnable = null
    }

    private fun cancelInitRetry() {
        initRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        initRetryRunnable = null
    }

    private fun cancelPendingReconnect() {
        pendingReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReconnectRunnable = null
    }

    private fun cancelPendingConnectOrPair() {
        pendingConnectOrPairRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingConnectOrPairRunnable = null
    }

    private fun cancelBtOnReconnect() {
        btOnReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        btOnReconnectRunnable = null
    }

    private fun flushQueuedSendIfAny() {
        val pending = queuedSendText ?: return
        cancelQueuedSend()
        val byteLen = pending.toByteArray(Charsets.UTF_8).size
        log("[串行投送] 通道已就绪，自动补发暂存剪贴板 ($byteLen B)...")
        val status = sendTextWithResult(pending)
        if (status != STATUS_SUCCESS) {
            listener.onMessageSent(pending, byteLen, false, status)
        }
    }

    private fun flushQueuedNextWriteIfAny() {
        val next = queuedNextWriteText ?: return
        queuedNextWriteText = null
        val byteLen = next.toByteArray(Charsets.UTF_8).size
        log("[并发写保护] 上一笔写入结束，自动续发暂存文本 ($byteLen B)...")
        val status = sendTextWithResult(next)
        if (status != STATUS_SUCCESS) {
            listener.onMessageSent(next, byteLen, false, status)
        }
    }

    private fun failInFlightWriteIfAny(status: Int) {
        val failedText = pendingWriteText
        val totalLen = pendingWriteTotalBytes
        pendingWriteText = null
        pendingWriteTotalBytes = 0
        writeQueue.clear()
        if (failedText != null) {
            mainHandler.post { listener.onMessageSent(failedText, totalLen, false, status) }
        }
        failQueuedNextWriteIfAny(status)
    }

    private fun failQueuedNextWriteIfAny(status: Int) {
        val queued = queuedNextWriteText ?: return
        queuedNextWriteText = null
        val byteLen = queued.toByteArray(Charsets.UTF_8).size
        mainHandler.post { listener.onMessageSent(queued, byteLen, false, status) }
    }

    private fun cancelQueuedSend() {
        queuedSendTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        queuedSendTimeoutRunnable = null
        queuedSendText = null
    }

    private fun cancelQueuedSendAndNotify(status: Int) {
        val pending = queuedSendText
        cancelQueuedSend()
        if (pending != null) {
            val byteLen = pending.toByteArray(Charsets.UTF_8).size
            mainHandler.post { listener.onMessageSent(pending, byteLen, false, status) }
        }
    }

    private fun isWriteInFlight(): Boolean = pendingWriteText != null || writeQueue.isNotEmpty()

    private fun isPhysicallyConnected(device: BluetoothDevice?): Boolean {
        if (device == null || adapter?.isEnabled != true) return false
        return try {
            bluetoothManager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED
        } catch (_: Exception) {
            false
        }
    }

    private fun isBrokenLinkWriteStatus(status: Int): Boolean {
        return status == STATUS_DEAD_OBJECT ||
            status == STATUS_ERROR_DEVICE_NOT_CONNECTED ||
            status == STATUS_ERROR_PROFILE_SERVICE_NOT_BOUND ||
            status == STATUS_ERROR_BLUETOOTH_NOT_ENABLED
    }

    private fun matchesTrackedDevice(device: BluetoothDevice): Boolean {
        val target = pendingBondDevice ?: currentDevice
        if (target != null) {
            val addrMatch = device.address.equals(target.address, ignoreCase = true)
            val nameMatch = !device.name.isNullOrEmpty() && !target.name.isNullOrEmpty() && device.name == target.name
            if (addrMatch || nameMatch) return true
        }
        val lastAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        val lastName = prefs.getString(BleConstants.KEY_LAST_NAME, null)
        if (lastAddr != null && device.address.equals(lastAddr, ignoreCase = true)) return true
        if (lastName != null && !device.name.isNullOrEmpty() && device.name == lastName) return true
        return SavedDeviceStore.loadAll(prefs).any { saved ->
            device.address.equals(saved.address, ignoreCase = true) ||
                (!device.name.isNullOrEmpty() && saved.name == device.name)
        }
    }

    private fun findLastBondedDevice(btAdapter: BluetoothAdapter): BluetoothDevice? {
        val lastAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        val lastName = prefs.getString(BleConstants.KEY_LAST_NAME, null)
        val bonded = btAdapter.bondedDevices?.toList().orEmpty()
        val byActive = bonded.firstOrNull { lastAddr != null && it.address.equals(lastAddr, ignoreCase = true) }
            ?: bonded.firstOrNull { lastName != null && it.name == lastName }
        if (byActive != null) return byActive

        for (saved in SavedDeviceStore.loadAll(prefs)) {
            val hit = bonded.firstOrNull { it.address.equals(saved.address, ignoreCase = true) }
                ?: bonded.firstOrNull { it.name == saved.name }
            if (hit != null) return hit
        }
        return currentDevice?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }
    }

    private fun handleIncomingBytes(bytes: ByteArray) {
        val text = bytes.toString(Charsets.UTF_8)
        listener.onMessageReceived(text, bytes.size)
    }

    private fun writeDescriptorCompat(
        g: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(descriptor, value)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = value
                @Suppress("DEPRECATION")
                if (g.writeDescriptor(descriptor)) STATUS_SUCCESS else STATUS_LEGACY_WRITE_FAILED
            }
        } catch (e: RuntimeException) {
            log("writeDescriptor 抛出异常(${e.javaClass.simpleName}): ${e.message}")
            STATUS_DEAD_OBJECT
        }
    }

    private fun writeCharacteristicCompat(
        g: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        value: ByteArray,
    ): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(
                    ch,
                    value,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                )
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                ch.value = value
                @Suppress("DEPRECATION")
                if (g.writeCharacteristic(ch)) STATUS_SUCCESS else STATUS_LEGACY_WRITE_FAILED
            }
        } catch (e: RuntimeException) {
            log("writeCharacteristic 抛出异常(${e.javaClass.simpleName}): ${e.message}")
            STATUS_DEAD_OBJECT
        }
    }

    private fun saveLastBonded(device: BluetoothDevice) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            SavedDeviceStore.upsert(prefs, device.address, device.name, makeActive = true)
        }
    }

    private fun removeSavedBondedRecord(address: String) {
        SavedDeviceStore.remove(prefs, address)
    }

    private fun updateDeviceBondInList(address: String, newBondState: Int) {
        val old = discoveredMap[address] ?: return
        discoveredMap[address] = old.copy(bondState = newBondState)
        mainHandler.post { listener.onDevicesUpdated(discoveredMap.values.toList()) }
    }

    private fun notifyState(stateText: String, device: BluetoothDevice?) {
        val devName = device?.name ?: prefs.getString(BleConstants.KEY_LAST_NAME, null)
        val devAddr = device?.address ?: prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        val bond = if (adapter?.isEnabled == true) device?.bondState else null
        val mtuVal = if (currentMtu > 23) currentMtu else null
        mainHandler.post { listener.onStateChanged(stateText, devName, devAddr, bond, mtuVal) }
    }

    private fun log(msg: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onLog(msg)
        } else {
            mainHandler.post { listener.onLog(msg) }
        }
    }

    companion object {
        const val STATUS_CONNECT_TIMEOUT = -100
        const val STATUS_BLUETOOTH_OFF = -101
        const val STATUS_DEAD_OBJECT = -102
        private const val STATUS_UNBONDED = -103
        private const val STATUS_NOT_READY = -2
        private const val STATUS_LEGACY_WRITE_FAILED = -1

        // BluetoothStatusCodes (Android 13+ / K70 Bluetooth.apk 实测值)
        private const val STATUS_SUCCESS = 0
        private const val STATUS_ERROR_BLUETOOTH_NOT_ENABLED = 1
        private const val STATUS_ERROR_DEVICE_NOT_CONNECTED = 4
        private const val STATUS_ERROR_PROFILE_SERVICE_NOT_BOUND = 9
        private const val STATUS_ERROR_GATT_WRITE_NOT_ALLOWED = 200
        private const val STATUS_ERROR_GATT_WRITE_REQUEST_BUSY = 201

        private const val MTU_TIMEOUT_MS = 1000L
        private const val SERVICE_DISCOVER_TIMEOUT_MS = 3000L
        private const val INIT_RETRY_DELAY_MS = 300L
        private const val BT_ON_RECONNECT_DELAY_MS = 500L
        private const val SCAN_STALE_TIMEOUT_MS = 2000L
        private const val SCAN_PRUNE_CHECK_MS = 500L
        private const val MAX_INIT_RETRIES = 2

        private val AUTH_DESYNC_STATUS_CODES = setOf(5, 15, 137)

        private fun writeStatusName(status: Int): String = when (status) {
            STATUS_SUCCESS -> "SUCCESS"
            STATUS_ERROR_BLUETOOTH_NOT_ENABLED -> "ERROR_BLUETOOTH_NOT_ENABLED"
            STATUS_ERROR_DEVICE_NOT_CONNECTED -> "ERROR_DEVICE_NOT_CONNECTED"
            STATUS_ERROR_PROFILE_SERVICE_NOT_BOUND -> "ERROR_PROFILE_SERVICE_NOT_BOUND"
            STATUS_ERROR_GATT_WRITE_NOT_ALLOWED -> "ERROR_GATT_WRITE_NOT_ALLOWED"
            STATUS_ERROR_GATT_WRITE_REQUEST_BUSY -> "ERROR_GATT_WRITE_REQUEST_BUSY"
            STATUS_DEAD_OBJECT -> "DEAD_OBJECT"
            STATUS_NOT_READY -> "NOT_READY"
            STATUS_LEGACY_WRITE_FAILED -> "LEGACY_WRITE_FAILED"
            else -> "CODE_$status"
        }

        fun bondStateName(state: Int?): String = when (state) {
            BluetoothDevice.BOND_BONDED -> "已配对(BONDED)"
            BluetoothDevice.BOND_BONDING -> "配对中(BONDING)"
            BluetoothDevice.BOND_NONE -> "未配对(NONE)"
            else -> "-"
        }
    }
}
