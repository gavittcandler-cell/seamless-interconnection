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
import kotlin.random.Random

data class DiscoveredDevice(
    val device: BluetoothDevice,
    val name: String,
    val address: String,
    val rssi: Int,
    val bondState: Int,
    val serviceDataHex: String,
)

data class PendingPairingState(
    val device: BluetoothDevice,
    val address: String,
    val name: String,
    val statusText: String,
    val isFailed: Boolean = false,
    val canRetry: Boolean = false,
)

interface BleClientListener {
    fun onLog(message: String)
    fun onStateChanged(stateText: String, deviceName: String?, address: String?, bondState: Int?, mtu: Int?)
    fun onDevicesUpdated(devices: List<DiscoveredDevice>)
    fun onMessageReceived(text: String, byteLength: Int)
    fun onClipboardTextReceived(msgId: Int, text: String, byteLength: Int): Boolean {
        onMessageReceived(text, byteLength)
        return true
    }
    fun onControlMessageReceived(msgType: Byte, payload: ByteArray) {}
    fun onMessageSent(text: String, byteLength: Int, success: Boolean, status: Int)
    fun onPendingPairingChanged(pending: PendingPairingState?) {}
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

    // 独立于已配对投送通道的首次配对流程状态（仅存放于内存，绝不落盘）
    private var pairingGatt: BluetoothGatt? = null
    private var pairingTextCharacteristic: BluetoothGattCharacteristic? = null
    private var pendingPairing: PendingPairingState? = null
    private var pairingMtu: Int = 23
    private var pairingHasStartedDiscovery = false
    private var pairingConnectRunnable: Runnable? = null
    private var pairingMtuTimeoutRunnable: Runnable? = null
    private var pairingDiscoverTimeoutRunnable: Runnable? = null

    // 多设备无感回连：非活跃候选已配对设备的底层 autoConnect=true 等待句柄
    private val standbyAutoGatts = LinkedHashMap<String, BluetoothGatt>()
    // 按设备地址维护的手动断开标记（大写 MAC），互不影响
    private val manuallyDisconnectedAddresses = HashSet<String>()

    private var pendingWriteText: String? = null
    private var pendingWriteTotalBytes: Int = 0
    private val writeQueue = ArrayDeque<ByteArray>()
    private var queuedNextWriteText: String? = null
    private var isAckWriteInFlight: Boolean = false
    private val pendingAckQueue = ArrayDeque<ByteArray>()
    private val incomingReassembler = FrameReassembler()
    private var nextMsgId: Int = Random.nextInt(1, 0x10000)

    private fun allocateMsgId(): Int {
        val id = nextMsgId and 0xFFFF
        nextMsgId = (id + 1) and 0xFFFF
        return id
    }

    private var currentMtu: Int = 23
    private var isChannelReady = false
    private var isInitializing = false
    private var hasStartedServiceDiscovery = false
    private var serviceDiscoverRetries = 0
    private var cccdWriteRetries = 0

    private var receiverRegistered = false
    private var isAutoReconnecting = false

    private var pendingReconnectRunnable: Runnable? = null
    private var pendingConnectOrPairRunnable: Runnable? = null
    private var pendingAutoConnectStartRunnable: Runnable? = null
    private val pendingStandbyConnectRunnables = ArrayList<Runnable>()
    private var mtuTimeoutRunnable: Runnable? = null
    private var serviceDiscoverTimeoutRunnable: Runnable? = null
    private var initRetryRunnable: Runnable? = null
    private var isHighPriorityActive = false
    private var priorityFallbackRunnable: Runnable? = null
    private var btOnReconnectRunnable: Runnable? = null

    private var queuedSendText: String? = null
    private var queuedSendTargetAddress: String? = null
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
                    if (gatt != null || standbyAutoGatts.isNotEmpty() || pairingGatt != null ||
                        isScanning || pendingReconnectRunnable != null || queuedSendText != null || isWriteInFlight()
                    ) {
                        log("[蓝牙状态] 检测到系统蓝牙关闭 ($label)，主动清理旧 GATT 与挂起任务")
                    }
                    stopScan()
                    failInFlightWriteIfAny(STATUS_BLUETOOTH_OFF)
                    cancelQueuedSendAndNotify(STATUS_BLUETOOTH_OFF)
                    closeStandbyAutoConnectGatts()
                    closeGattSafely()
                    if (pendingPairing != null && !pendingPairing!!.isFailed) {
                        failPendingPairing("蓝牙已关闭，配对已中断", canRetry = true)
                    } else {
                        closePairingGattOnly()
                    }
                    notifyState("蓝牙已关闭", currentDevice)
                }
                BluetoothAdapter.STATE_ON -> {
                    log("[蓝牙状态] 检测到系统蓝牙已开启 (STATE_ON)")
                    cancelBtOnReconnect()
                    val task = Runnable {
                        btOnReconnectRunnable = null
                        if (adapter?.isEnabled == true && !hasActivePairingInProgress()) {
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
            val matchesPending = matchesPendingPairingDevice(device)
            if (!matchesPending && !matchesSavedOrActiveDevice(device)) return

            log("配对状态变化: ${device.name ?: device.address} | ${bondStateName(prevState)} -> ${bondStateName(state)}")
            updateDeviceBondInList(device.address, state)

            if (matchesPending) {
                when (state) {
                    BluetoothDevice.BOND_BONDING -> {
                        updatePendingPairing(
                            statusText = "配对中（请在手机与电脑弹窗确认）",
                            isFailed = false,
                            canRetry = false,
                        )
                    }
                    BluetoothDevice.BOND_BONDED -> {
                        SavedDeviceStore.upsert(prefs, device.address, device.name, makeActive = true)
                        manuallyDisconnectedAddresses.remove(device.address.uppercase())
                        val promotedGatt = pairingGatt
                        val promotedChar = pairingTextCharacteristic
                        val promotedMtu = pairingMtu
                        clearPairingStateOnly()

                        closeStandbyAutoConnectGatts()
                        closeGattSafely()
                        currentDevice = device
                        if (promotedGatt != null) {
                            gatt = promotedGatt
                            currentMtu = promotedMtu
                            textCharacteristic = promotedChar
                            if (promotedChar != null) {
                                log("系统配对完成 (BOND_BONDED)，已保存设备并继续开启 Notify 订阅...")
                                cccdWriteRetries = 0
                                enableNotifications(promotedGatt, promotedChar)
                            } else {
                                log("系统配对完成 (BOND_BONDED)，已保存设备并重新推进服务发现与订阅...")
                                startL4Initialization(promotedGatt, fromAuto = false)
                            }
                        } else {
                            log("系统配对完成 (BOND_BONDED)，已保存设备并自动发起 GATT 建连...")
                            connectGattInternal(device, autoConnect = false)
                        }
                    }
                    BluetoothDevice.BOND_NONE -> {
                        if (prevState == BluetoothDevice.BOND_BONDING) {
                            log("系统配对失败或被取消，关闭残留物理连接")
                            failPendingPairing(
                                "配对未完成，请检查电脑是否开启「当新的蓝牙设备要连接时通知我」",
                                canRetry = true,
                            )
                            notifyState("配对未完成", device)
                        }
                    }
                }
                return
            }

            // 已保存/已配对设备的系统配对状态变更
            when (state) {
                BluetoothDevice.BOND_NONE -> {
                    if (prevState == BluetoothDevice.BOND_BONDED) {
                        val addrKey = device.address.uppercase()
                        manuallyDisconnectedAddresses.remove(addrKey)
                        closeStandbyAutoGattFor(addrKey)
                        val isActiveTarget = gatt?.device?.address.equals(device.address, ignoreCase = true) ||
                            currentDevice?.address.equals(device.address, ignoreCase = true)
                        log("检测到目标设备已在系统层取消配对 (BOND_BONDED -> BOND_NONE)，清理该设备记录: ${device.name ?: device.address}")
                        removeSavedBondedRecord(device.address)
                        if (isActiveTarget) {
                            failInFlightWriteIfAny(STATUS_UNBONDED)
                            cancelQueuedSendAndNotify(STATUS_UNBONDED)
                            closeGattSafely()
                            currentDevice = null
                            notifyState("已取消配对，请重新配对", device)
                        } else {
                            notifyState(
                                if (isChannelReady) "已就绪（可双向收发）" else "未连接",
                                currentDevice,
                            )
                        }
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

                    if (isManuallyDisconnected(dev.address)) {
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

                    if (dev.bondState == BluetoothDevice.BOND_BONDED && !isManuallyDisconnected(dev.address)) {
                        val delayMs = if (wasAutoWaiting) 2000L else 1000L
                        log("设备已配对 (BOND_BONDED)，${delayMs / 1000} 秒后切入 autoConnect=true 等待靠近自动回连...")
                        notifyState("超距/意外断开，等待靠近自动回连...", dev)
                        scheduleAutoReconnectForCandidates(delayMs, preferredDevice = dev)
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
                    log("未找到专用服务 (9f6a4c10-...)（共发现 ${g.services.size} 个服务）")
                    if (g.device.bondState != BluetoothDevice.BOND_BONDED) {
                        closeGattSafely()
                        notifyState("非无感互联设备，已断开", g.device)
                    } else {
                        notifyState("电脑端服务未就绪", g.device)
                    }
                    return@post
                }
                val ch = service.getCharacteristic(BleConstants.CHAR_UUID)
                if (ch == null) {
                    isInitializing = false
                    textCharacteristic = null
                    log("找到专用服务，但缺少专用特征 (9f6a4c11-...)")
                    if (g.device.bondState != BluetoothDevice.BOND_BONDED) {
                        closeGattSafely()
                        notifyState("非无感互联设备，已断开", g.device)
                    } else {
                        notifyState("电脑端特征未就绪", g.device)
                    }
                    return@post
                }
                textCharacteristic = ch
                if (g.device.bondState != BluetoothDevice.BOND_BONDED) {
                    log("检测到未配对设备进入投送通道，断开并交由配对流程处理")
                    closeGattSafely()
                    notifyState("设备未配对", g.device)
                    return@post
                }

                log("已发现专用 128-bit 服务与特征，设备已配对 (BOND_BONDED)，免确认直接开启 Notify 订阅...")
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
                incomingReassembler.reset()
                isAckWriteInFlight = false
                pendingAckQueue.clear()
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
                handleIncomingBytes(g, copied)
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
                    handleIncomingBytes(g, copied)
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

                if (isAckWriteInFlight) {
                    isAckWriteInFlight = false
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        log("[反向回执] 已向电脑发送剪贴板写入确认回执")
                    } else {
                        log("[反向回执] 向电脑发送确认回执失败 (status=$status)")
                    }
                    if (!flushPendingAckIfAny()) {
                        flushQueuedNextWriteIfAny()
                    }
                    schedulePriorityFallbackIfNeeded(g)
                    return@post
                }

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val failedText = pendingWriteText ?: ""
                    val totalLen = pendingWriteTotalBytes
                    pendingWriteText = null
                    pendingWriteTotalBytes = 0
                    writeQueue.clear()
                    listener.onMessageSent(failedText, totalLen, false, status)
                    if (!flushPendingAckIfAny()) {
                        flushQueuedNextWriteIfAny()
                    }
                    schedulePriorityFallbackIfNeeded(g)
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
                            if (!flushPendingAckIfAny()) {
                                flushQueuedNextWriteIfAny()
                            }
                            schedulePriorityFallbackIfNeeded(g)
                        }
                    }
                    return@post
                }

                val sent = pendingWriteText ?: ""
                val totalLen = pendingWriteTotalBytes
                pendingWriteText = null
                pendingWriteTotalBytes = 0
                listener.onMessageSent(sent, totalLen, true, status)
                if (!flushPendingAckIfAny()) {
                    flushQueuedNextWriteIfAny()
                }
                schedulePriorityFallbackIfNeeded(g)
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

    fun getSavedDevices(): List<SavedDevice> {
        val btAdapter = adapter
        if (btAdapter != null && btAdapter.isEnabled) {
            val bondedAddrs = btAdapter.bondedDevices?.map { it.address }?.toSet()
            if (bondedAddrs != null) {
                return SavedDeviceStore.pruneUnbonded(prefs, bondedAddrs)
            }
        }
        return SavedDeviceStore.loadAll(prefs)
    }

    fun getPendingPairing(): PendingPairingState? = pendingPairing

    fun isDeviceSaved(address: String): Boolean =
        getSavedDevices().any { it.address.equals(address, ignoreCase = true) }

    fun getActiveSavedAddress(): String? = SavedDeviceStore.getActiveAddress(prefs)

    /**
     * 切换到应用已保存列表中的指定已配对设备并建连：
     * - 仅允许连接系统已配对 (BOND_BONDED) 的设备，绝不对未配对设备执行写入保存；
     * - 若该设备当前已就绪，保持连接不变；
     * - 否则切换活跃目标并断开旧设备连接，向新设备发起建连。
     */
    fun connectSavedDevice(address: String): Boolean {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            log("蓝牙未开启，无法切换并连接设备")
            return false
        }
        val savedList = getSavedDevices()
        val saved = savedList.firstOrNull { it.address.equals(address, ignoreCase = true) }
        if (isChannelReady() && gatt?.device?.address.equals(address, ignoreCase = true)) {
            if (gatt?.device?.bondState == BluetoothDevice.BOND_BONDED) {
                SavedDeviceStore.upsert(prefs, address, gatt?.device?.name ?: saved?.name, makeActive = true)
            }
            log("目标设备已就绪，无需重复连接: ${saved?.name ?: address}")
            return true
        }
        val bonded = btAdapter.bondedDevices?.toList().orEmpty()
        val matched = bonded.firstOrNull { it.address.equals(address, ignoreCase = true) }
            ?: saved?.let { s -> bonded.firstOrNull { it.name == s.name } }
        if (matched == null || matched.bondState != BluetoothDevice.BOND_BONDED) {
            log("目标设备未在系统蓝牙中完成配对，拒绝直接连接并清理残留记录: $address")
            SavedDeviceStore.remove(prefs, address)
            notifyState(if (isChannelReady) "已就绪（可双向收发）" else "未连接", currentDevice)
            return false
        }
        manuallyDisconnectedAddresses.remove(matched.address.uppercase())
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
        val addrKey = address.uppercase()
        val wasActive = currentDevice?.address.equals(address, ignoreCase = true) ||
            gatt?.device?.address.equals(address, ignoreCase = true)
        manuallyDisconnectedAddresses.remove(addrKey)
        closeStandbyAutoGattFor(addrKey)
        SavedDeviceStore.remove(prefs, address)
        log("已从应用已配对列表中移除设备: $address")
        if (wasActive) {
            stopScan()
            cancelBtOnReconnect()
            cancelQueuedSend()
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
        log("开始扫描专用 128-bit UUID 广播设备...")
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
        val bondState = device.bondState
        if (bondState == BluetoothDevice.BOND_BONDED) {
            cancelPendingConnectOrPair()
            manuallyDisconnectedAddresses.remove(device.address.uppercase())
            closeStandbyAutoConnectGatts()
            cancelQueuedSendIfTargetMismatch(device.address)
            currentDevice = device
            log("目标设备已配对 (BOND_BONDED)，免确认直接建连: ${device.name ?: device.address}")
            notifyState("连接中...", device)
            val task = Runnable {
                pendingConnectOrPairRunnable = null
                if (!isManuallyDisconnected(device.address)) {
                    connectGattInternal(device, autoConnect = false)
                }
            }
            pendingConnectOrPairRunnable = task
            mainHandler.postDelayed(task, GATT_CLEANUP_BUFFER_MS)
        } else {
            log("目标设备未配对 (${bondStateName(bondState)})，启动独立配对流程: ${device.name ?: device.address}")
            startPairingFlow(device)
        }
    }

    fun retryPairing(): Boolean {
        val current = pendingPairing ?: return false
        if (adapter?.isEnabled != true) {
            log("[配对重试] 蓝牙未开启，无法重试配对")
            failPendingPairing("蓝牙未开启，请先开启系统蓝牙后重试", canRetry = true)
            return false
        }
        log("[配对重试] 重新发起配对: ${current.name} (${current.address})")
        startPairingFlow(current.device)
        return true
    }

    fun cancelPairing() {
        val prev = pendingPairing
        clearPairingStateOnly()
        if (prev != null) {
            log("[配对取消] 已取消待配对设备: ${prev.name} (${prev.address})")
        }
        if (gatt == null && adapter?.isEnabled == true) {
            reconnectLastBondedSilent()
        }
    }

    private fun startPairingFlow(device: BluetoothDevice) {
        if (adapter?.isEnabled != true) {
            pendingPairing = PendingPairingState(
                device = device,
                address = device.address,
                name = device.name ?: device.address,
                statusText = "蓝牙未开启，请先开启系统蓝牙",
                isFailed = true,
                canRetry = true,
            )
            emitPendingPairingChanged()
            return
        }
        // 配对流程独立于已配对通道：暂停待命自动回连，但绝不修改已配对设备的手动断开状态与发送队列
        closeStandbyAutoConnectGatts()
        closePairingGattOnly()
        cancelPairingConnect()

        pendingPairing = PendingPairingState(
            device = device,
            address = device.address,
            name = device.name ?: device.address,
            statusText = "正在连接并校验设备服务...",
            isFailed = false,
            canRetry = false,
        )
        emitPendingPairingChanged()

        val task = Runnable {
            pairingConnectRunnable = null
            val activePending = pendingPairing ?: return@Runnable
            if (!activePending.address.equals(device.address, ignoreCase = true) || activePending.isFailed) {
                return@Runnable
            }
            val newGatt = try {
                device.connectGatt(context, false, pairingGattCallback, BluetoothDevice.TRANSPORT_LE)
            } catch (e: RuntimeException) {
                log("[配对流程] connectGatt 抛出异常(${e.javaClass.simpleName}): ${e.message}")
                null
            }
            if (newGatt == null) {
                failPendingPairing("无法建立配对连接，请重试", canRetry = true)
                return@Runnable
            }
            pairingGatt = newGatt
        }
        pairingConnectRunnable = task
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
     * - 存在进行中的新设备配对流程时直接跳过，避免串台；
     * - 若通道真实就绪或已有活跃/挂起中的 GATT 对象，则不做打断；
     * - 若无活跃连接，则对全部未手动断开的已配对电脑同时挂起底层 autoConnect=true 等待。
     */
    fun reconnectLastBondedSilent(): Boolean {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            log("[静默建连] 蓝牙未开启，跳过自动建连")
            return false
        }
        if (hasActivePairingInProgress()) {
            log("[静默建连] 当前存在新设备配对流程，跳过后台自动回连")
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
        return startAutoConnectForCandidates(btAdapter, preferredDevice = null)
    }

    /**
     * 串行建连并投送：
     * - 若传入 targetAddress（前台卡片投送），严格绑定该目标设备，未配对直接失败，绝不转投其他电脑；
     * - 若未传入 targetAddress（快捷磁贴投送），优先使用当前已就绪通道，未就绪时按活跃优先尝试已配对设备。
     */
    fun sendTextOrConnectAndSend(
        text: String,
        connectTimeoutMs: Long = 5000L,
        targetAddress: String? = null,
    ): Boolean {
        val rawPayload = text.toByteArray(Charsets.UTF_8)
        if (rawPayload.isEmpty()) {
            log("[发送拒绝] 剪贴板文本为空")
            mainHandler.post { listener.onMessageSent(text, 0, false, STATUS_PAYLOAD_EMPTY) }
            return true
        }
        if (rawPayload.size > FrameCodec.MAX_MESSAGE_BYTES) {
            log("[发送拒绝] 文本长度 ${rawPayload.size} B 超过 16 KB (${FrameCodec.MAX_MESSAGE_BYTES} B) 上限")
            mainHandler.post {
                listener.onMessageSent(text, rawPayload.size, false, STATUS_PAYLOAD_TOO_LARGE)
            }
            return true
        }

        val currentReadyMatch = isChannelReady && gatt != null && textCharacteristic != null &&
            (targetAddress == null || gatt?.device?.address.equals(targetAddress, ignoreCase = true))
        if (currentReadyMatch) {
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
        val matched = if (targetAddress != null) {
            findBondedDeviceByAddress(btAdapter, targetAddress)
        } else {
            findLastBondedDevice(btAdapter)
        }
        if (matched == null || matched.bondState != BluetoothDevice.BOND_BONDED) {
            log("[串行投送] 未找到已配对目标电脑 (target=${targetAddress ?: "auto"})，请先完成配对")
            return false
        }

        manuallyDisconnectedAddresses.remove(matched.address.uppercase())
        cancelQueuedSend()
        queuedSendText = text
        queuedSendTargetAddress = matched.address
        currentDevice = matched
        val payloadBytes = text.toByteArray(Charsets.UTF_8).size
        val timeoutTask = Runnable {
            val expired = queuedSendText ?: return@Runnable
            queuedSendText = null
            queuedSendTargetAddress = null
            queuedSendTimeoutRunnable = null
            log("[串行投送] 直连/初始化超时 (${connectTimeoutMs}ms)，放弃本次投送并退回后台 autoConnect=true")
            mainHandler.post { listener.onMessageSent(expired, payloadBytes, false, STATUS_CONNECT_TIMEOUT) }
            if (!isChannelReady && !isManuallyDisconnected(matched.address) &&
                !hasActivePairingInProgress() && adapter?.isEnabled == true
            ) {
                val activeGatt = gatt
                if (activeGatt == null || (!isPhysicallyConnected(activeGatt.device) && !isAutoReconnecting)) {
                    startAutoConnectForCandidates(btAdapter, preferredDevice = matched)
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

        val hadOldGatt = gatt != null || standbyAutoGatts.isNotEmpty()
        closeStandbyAutoConnectGatts()
        if (hadOldGatt) {
            closeGattSafely()
            cancelPendingConnectOrPair()
            log("[串行投送] 通道未就绪，已清理旧句柄并暂存剪贴板 ($payloadBytes B)，${GATT_CLEANUP_BUFFER_MS}ms 后发起直连 (autoConnect=false)...")
            val task = Runnable {
                pendingConnectOrPairRunnable = null
                if (queuedSendText != null &&
                    !isManuallyDisconnected(matched.address) &&
                    !hasActivePairingInProgress() &&
                    adapter?.isEnabled == true
                ) {
                    connectGattInternal(matched, autoConnect = false)
                }
            }
            pendingConnectOrPairRunnable = task
            mainHandler.postDelayed(task, GATT_CLEANUP_BUFFER_MS)
        } else {
            log("[串行投送] 通道未就绪，暂存剪贴板 ($payloadBytes B) 并发起立即直连 (autoConnect=false)...")
            connectGattInternal(matched, autoConnect = false)
        }
        return true
    }

    /**
     * 通过既有 BLE GATT Write 通道发送扩展控制信令（如 P2P_REQUEST 0x10 / P2P_CLOSE 0x13）。
     * 复用 pendingAckQueue 队列，不干扰正向文本投送回执。
     */
    fun sendControlMessage(msgType: Byte, payload: ByteArray): Boolean {
        val g = gatt
        val ch = textCharacteristic
        if (g == null || ch == null || !isChannelReady()) {
            log("[BLE 信令] 通道未就绪，无法发送控制信令 msgType=0x${"%02X".format(msgType)}")
            return false
        }
        val maxFrame = FrameCodec.resolveMaxFrameBytes(currentMtu)
        val frames = FrameCodec.encodeMessage(payload, allocateMsgId(), maxFrame, msgType)
        if (frames.isEmpty()) {
            log("[BLE 信令] 控制信令编码失败 msgType=0x${"%02X".format(msgType)}")
            return false
        }
        if (isWriteInFlight()) {
            for (frame in frames) {
                pendingAckQueue.addLast(frame)
            }
            log("[BLE 信令] 当前有写入在途，控制信令已排队 (msgType=0x${"%02X".format(msgType)}, ${frames.size} 帧)")
            return true
        }
        for (i in 1 until frames.size) {
            pendingAckQueue.addLast(frames[i])
        }
        return dispatchAckFrame(g, ch, frames[0])
    }

    fun sendText(text: String, targetAddress: String? = null): Boolean {
        if (targetAddress != null && !gatt?.device?.address.equals(targetAddress, ignoreCase = true)) {
            log("[发送拒绝] 当前活跃通道与目标设备不一致 (target=$targetAddress)")
            return false
        }
        val status = sendTextWithResult(text)
        if (status == STATUS_SUCCESS) return true
        if (isBrokenLinkWriteStatus(status)) {
            val btAdapter = adapter
            val targetDev = gatt?.device ?: currentDevice
            val manuallyDisconnected = targetDev != null && isManuallyDisconnected(targetDev.address)
            if (!manuallyDisconnected && !hasActivePairingInProgress() && btAdapter != null && btAdapter.isEnabled) {
                scheduleAutoReconnectForCandidates(1000L, preferredDevice = targetDev)
            }
        }
        return false
    }

    fun disconnect(targetAddress: String? = null) {
        stopScan()
        cancelBtOnReconnect()
        val addrToDisconnect = targetAddress ?: gatt?.device?.address ?: currentDevice?.address
        if (addrToDisconnect != null) {
            manuallyDisconnectedAddresses.add(addrToDisconnect.uppercase())
            closeStandbyAutoGattFor(addrToDisconnect.uppercase())
        }
        if (targetAddress != null && !gatt?.device?.address.equals(targetAddress, ignoreCase = true)) {
            log("已标记设备为手动断开: $targetAddress")
            return
        }
        cancelQueuedSend()
        val wasAutoWaiting = isAutoReconnecting
        val hadGatt = gatt != null
        val disconnectedDevice = gatt?.device ?: currentDevice
        closeGattSafely()
        if (hadGatt) {
            if (wasAutoWaiting) {
                log("已手动取消自动回连等待")
            } else {
                log("主动断开 BLE 连接（不触发自动回连）...")
            }
            notifyState("已手动断开", disconnectedDevice)
        } else {
            log("当前无活跃连接")
        }
    }

    fun release() {
        stopScan()
        cancelBtOnReconnect()
        cancelQueuedSend()
        clearPairingStateOnly()
        closeStandbyAutoConnectGatts()
        closeGattSafely()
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
        if (payload.isEmpty()) {
            log("[发送拒绝] 剪贴板文本为空")
            return STATUS_PAYLOAD_EMPTY
        }
        if (payload.size > FrameCodec.MAX_MESSAGE_BYTES) {
            log("[发送拒绝] 文本长度 ${payload.size} B 超过 16 KB (${FrameCodec.MAX_MESSAGE_BYTES} B) 上限")
            return STATUS_PAYLOAD_TOO_LARGE
        }

        // #10 多片并发写保护：当前有分片在途时绝不清空队列，暂存待当前消息发完后自动续发
        if (isWriteInFlight()) {
            queuedNextWriteText = text
            log("[并发写保护] 当前已有写入在途，保留在途分片队列并暂存新文本 (${payload.size} B) 待续发")
            return STATUS_SUCCESS
        }

        val maxFrameBytes = FrameCodec.resolveMaxFrameBytes(currentMtu)
        val msgId = allocateMsgId()
        val encodedFrames = FrameCodec.encodeMessage(payload, msgId, maxFrameBytes)
        if (encodedFrames.isEmpty()) {
            log("[发送拒绝] 分片编码失败 (payload=${payload.size} B, maxFrame=$maxFrameBytes B)")
            return STATUS_PAYLOAD_TOO_LARGE
        }
        writeQueue.clear()
        for (frame in encodedFrames) {
            writeQueue.addLast(frame)
        }
        val chunkCount = writeQueue.size
        if (chunkCount > 1) {
            log("文本共 ${payload.size} B，按单帧上限 $maxFrameBytes B 封装为 $chunkCount 帧 (msgId=$msgId) 串行发送...")
        }
        pendingWriteText = text
        pendingWriteTotalBytes = payload.size
        boostConnectionPriorityIfNeeded(g, chunkCount)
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
            } else {
                schedulePriorityFallbackIfNeeded(g)
            }
        }
        return writeStatus
    }

    private fun resetBrokenGattAndFallback(g: BluetoothGatt) {
        val dev = g.device
        failInFlightWriteIfAny(STATUS_ERROR_DEVICE_NOT_CONNECTED)
        closeGattSafely()
        if (!isManuallyDisconnected(dev.address) && !hasActivePairingInProgress() &&
            adapter?.isEnabled == true && dev.bondState == BluetoothDevice.BOND_BONDED
        ) {
            scheduleAutoReconnectForCandidates(1000L, preferredDevice = dev)
        }
    }

    private val pairingGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g === gatt) {
                gattCallback.onConnectionStateChange(g, status, newState)
                return
            }
            mainHandler.post {
                if (g === gatt) {
                    gattCallback.onConnectionStateChange(g, status, newState)
                    return@post
                }
                if (g !== pairingGatt) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val dev = g.device
                    closePairingGattOnly()
                    val activePending = pendingPairing
                    if (activePending != null && !activePending.isFailed && dev.bondState != BluetoothDevice.BOND_BONDED) {
                        log("[配对流程] 连接断开 (status=$status): ${dev.name ?: dev.address}")
                        failPendingPairing(
                            "连接断开或配对超时 (status=$status)，请检查电脑是否开启「当新的蓝牙设备要连接时通知我」",
                            canRetry = true,
                        )
                    }
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    pairingHasStartedDiscovery = false
                    pairingMtu = 23
                    updatePendingPairing("已建连，正在协商并校验服务...", isFailed = false, canRetry = false)
                    val mtuRequested = try {
                        g.requestMtu(BleConstants.REQUESTED_MTU)
                    } catch (_: RuntimeException) {
                        false
                    }
                    if (!mtuRequested) {
                        proceedPairingDiscoverServices(g)
                    } else {
                        cancelPairingMtuTimeout()
                        val timeout = Runnable {
                            pairingMtuTimeoutRunnable = null
                            if (g === pairingGatt && !pairingHasStartedDiscovery) {
                                proceedPairingDiscoverServices(g)
                            }
                        }
                        pairingMtuTimeoutRunnable = timeout
                        mainHandler.postDelayed(timeout, MTU_TIMEOUT_MS)
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g === gatt) {
                gattCallback.onMtuChanged(g, mtu, status)
                return
            }
            mainHandler.post {
                if (g === gatt) {
                    gattCallback.onMtuChanged(g, mtu, status)
                    return@post
                }
                if (g !== pairingGatt) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                cancelPairingMtuTimeout()
                pairingMtu = mtu
                if (!pairingHasStartedDiscovery) {
                    proceedPairingDiscoverServices(g)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g === gatt) {
                gattCallback.onServicesDiscovered(g, status)
                return
            }
            mainHandler.post {
                if (g === gatt) {
                    gattCallback.onServicesDiscovered(g, status)
                    return@post
                }
                if (g !== pairingGatt) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                cancelPairingDiscoverTimeout()
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("[配对流程] 服务发现失败 (status=$status)，断开连接")
                    failPendingPairing("服务发现失败 (status=$status)，请重试", canRetry = true)
                    return@post
                }
                val service = g.getService(BleConstants.SERVICE_UUID)
                val ch = service?.getCharacteristic(BleConstants.CHAR_UUID)
                if (service == null || ch == null) {
                    log("[配对流程] 未发现无感互联专用服务/特征，直接断开且不发起配对: ${g.device.name ?: g.device.address}")
                    failPendingPairing("该设备未提供无感互联专用服务，已自动断开", canRetry = false)
                    return@post
                }
                pairingTextCharacteristic = ch
                if (g.device.bondState == BluetoothDevice.BOND_BONDED) {
                    // 极少数场景：系统层面在连接过程中已完成绑定
                    SavedDeviceStore.upsert(prefs, g.device.address, g.device.name, makeActive = true)
                    manuallyDisconnectedAddresses.remove(g.device.address.uppercase())
                    val promotedGatt = pairingGatt
                    val promotedMtu = pairingMtu
                    clearPairingStateOnly()
                    closeStandbyAutoConnectGatts()
                    closeGattSafely()
                    currentDevice = g.device
                    if (promotedGatt != null) {
                        gatt = promotedGatt
                        currentMtu = promotedMtu
                        textCharacteristic = ch
                        cccdWriteRetries = 0
                        enableNotifications(promotedGatt, ch)
                    }
                    return@post
                }
                log("[配对流程] 专用 128-bit 服务校验通过，发起系统配对 (createBond)...")
                updatePendingPairing("配对中（请在手机与电脑弹窗确认）", isFailed = false, canRetry = false)
                val started = try {
                    g.device.createBond()
                } catch (e: RuntimeException) {
                    log("[配对流程] createBond 异常: ${e.message}")
                    false
                }
                if (!started) {
                    log("[配对流程] createBond() 返回 false，请重试或检查系统蓝牙状态")
                    failPendingPairing(
                        "发起系统配对失败，请检查电脑是否开启「当新的蓝牙设备要连接时通知我」",
                        canRetry = true,
                    )
                }
            }
        }

        override fun onServiceChanged(g: BluetoothGatt) {
            if (g === gatt) gattCallback.onServiceChanged(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (g === gatt) gattCallback.onDescriptorWrite(g, descriptor, status)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (g === gatt) gattCallback.onCharacteristicChanged(g, characteristic, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (g === gatt) {
                @Suppress("DEPRECATION")
                gattCallback.onCharacteristicChanged(g, characteristic)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (g === gatt) gattCallback.onCharacteristicWrite(g, characteristic, status)
        }
    }

    private val standbyGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g === gatt) {
                gattCallback.onConnectionStateChange(g, status, newState)
                return
            }
            mainHandler.post {
                if (g === gatt) {
                    gattCallback.onConnectionStateChange(g, status, newState)
                    return@post
                }
                val addrKey = g.device.address.uppercase()
                if (standbyAutoGatts[addrKey] !== g) {
                    closeDetachedGattSafely(g)
                    return@post
                }
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("[多设备待命] 候选设备 ${g.device.name ?: addrKey} 链路未建立/断开 (status=$status)，继续低功耗等待")
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (hasActivePairingInProgress() || adapter?.isEnabled != true || isManuallyDisconnected(addrKey)) {
                        closeStandbyAutoGattFor(addrKey)
                        return@post
                    }
                    // 该候选设备率先进入范围并连上：晋升为主通道并关闭其他待命句柄
                    standbyAutoGatts.remove(addrKey)
                    closeStandbyAutoConnectGatts()
                    closeGattSafely()
                    gatt = g
                    currentDevice = g.device
                    isAutoReconnecting = false
                    if (g.device.bondState == BluetoothDevice.BOND_BONDED) {
                        SavedDeviceStore.upsert(prefs, g.device.address, g.device.name, makeActive = true)
                    }
                    log("[多设备无感回连] 候选设备 ${g.device.name ?: addrKey} 率先进入范围，切换为当前活跃连接")
                    startL4Initialization(g, fromAuto = true)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g === gatt) gattCallback.onMtuChanged(g, mtu, status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g === gatt) gattCallback.onServicesDiscovered(g, status)
        }

        override fun onServiceChanged(g: BluetoothGatt) {
            if (g === gatt) gattCallback.onServiceChanged(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (g === gatt) gattCallback.onDescriptorWrite(g, descriptor, status)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (g === gatt) gattCallback.onCharacteristicChanged(g, characteristic, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (g === gatt) {
                @Suppress("DEPRECATION")
                gattCallback.onCharacteristicChanged(g, characteristic)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (g === gatt) gattCallback.onCharacteristicWrite(g, characteristic, status)
        }
    }

    private fun proceedPairingDiscoverServices(g: BluetoothGatt) {
        if (g !== pairingGatt) return
        cancelPairingMtuTimeout()
        cancelPairingDiscoverTimeout()
        pairingHasStartedDiscovery = true
        updatePendingPairing("正在校验无感互联专用服务...", isFailed = false, canRetry = false)
        val started = try {
            g.discoverServices()
        } catch (_: RuntimeException) {
            false
        }
        if (!started) {
            failPendingPairing("启动服务发现失败，请重试", canRetry = true)
            return
        }
        val timeout = Runnable {
            pairingDiscoverTimeoutRunnable = null
            if (g === pairingGatt && pendingPairing?.isFailed == false) {
                log("[配对流程] 服务发现超时 (${SERVICE_DISCOVER_TIMEOUT_MS}ms)，断开连接")
                failPendingPairing("校验服务超时，请重试", canRetry = true)
            }
        }
        pairingDiscoverTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, SERVICE_DISCOVER_TIMEOUT_MS)
    }

    private fun updatePendingPairing(statusText: String, isFailed: Boolean, canRetry: Boolean) {
        val current = pendingPairing ?: return
        pendingPairing = current.copy(
            statusText = statusText,
            isFailed = isFailed,
            canRetry = canRetry,
        )
        emitPendingPairingChanged()
    }

    private fun failPendingPairing(reason: String, canRetry: Boolean) {
        closePairingGattOnly()
        cancelPairingConnect()
        val current = pendingPairing ?: return
        pendingPairing = current.copy(
            statusText = reason,
            isFailed = true,
            canRetry = canRetry,
        )
        emitPendingPairingChanged()
    }

    private fun clearPairingStateOnly() {
        cancelPairingConnect()
        cancelPairingMtuTimeout()
        cancelPairingDiscoverTimeout()
        pairingGatt = null
        pairingTextCharacteristic = null
        pairingMtu = 23
        pairingHasStartedDiscovery = false
        val hadPending = pendingPairing != null
        pendingPairing = null
        if (hadPending) {
            emitPendingPairingChanged()
        }
    }

    private fun closePairingGattOnly() {
        cancelPairingMtuTimeout()
        cancelPairingDiscoverTimeout()
        pairingTextCharacteristic = null
        pairingMtu = 23
        pairingHasStartedDiscovery = false
        val old = pairingGatt
        pairingGatt = null
        if (old != null) {
            try {
                old.disconnect()
            } catch (_: Exception) {
            }
            try {
                old.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun cancelPairingConnect() {
        pairingConnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pairingConnectRunnable = null
    }

    private fun cancelPairingMtuTimeout() {
        pairingMtuTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pairingMtuTimeoutRunnable = null
    }

    private fun cancelPairingDiscoverTimeout() {
        pairingDiscoverTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pairingDiscoverTimeoutRunnable = null
    }

    private fun emitPendingPairingChanged() {
        val snapshot = pendingPairing
        mainHandler.post { listener.onPendingPairingChanged(snapshot) }
    }

    private fun hasActivePairingInProgress(): Boolean {
        val p = pendingPairing ?: return false
        return !p.isFailed
    }

    private fun isManuallyDisconnected(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        return manuallyDisconnectedAddresses.contains(address.uppercase())
    }

    private fun closeStandbyAutoGattFor(addrUpper: String) {
        val old = standbyAutoGatts.remove(addrUpper) ?: return
        try {
            old.disconnect()
        } catch (_: Exception) {
        }
        try {
            old.close()
        } catch (_: Exception) {
        }
    }

    private fun cancelPendingStandbyConnects() {
        if (pendingStandbyConnectRunnables.isEmpty()) return
        for (task in pendingStandbyConnectRunnables) {
            mainHandler.removeCallbacks(task)
        }
        pendingStandbyConnectRunnables.clear()
    }

    private fun cancelPendingAutoConnectStart() {
        pendingAutoConnectStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAutoConnectStartRunnable = null
    }

    private fun closeStandbyAutoConnectGatts() {
        cancelPendingStandbyConnects()
        cancelPendingAutoConnectStart()
        if (standbyAutoGatts.isEmpty()) return
        val copy = standbyAutoGatts.values.toList()
        standbyAutoGatts.clear()
        for (g in copy) {
            try {
                g.disconnect()
            } catch (_: Exception) {
            }
            try {
                g.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun collectAutoReconnectCandidates(
        btAdapter: BluetoothAdapter,
        preferredDevice: BluetoothDevice?,
    ): List<BluetoothDevice> {
        val bonded = btAdapter.bondedDevices?.toList().orEmpty()
        if (bonded.isEmpty()) return emptyList()

        val result = ArrayList<BluetoothDevice>()
        val seen = HashSet<String>()

        fun tryAdd(dev: BluetoothDevice?) {
            if (dev == null || dev.bondState != BluetoothDevice.BOND_BONDED) return
            val key = dev.address.uppercase()
            if (isManuallyDisconnected(key)) return
            if (seen.add(key)) {
                result.add(dev)
            }
        }

        if (preferredDevice != null) {
            val resolvedPreferred = bonded.firstOrNull { it.address.equals(preferredDevice.address, ignoreCase = true) }
                ?: preferredDevice
            tryAdd(resolvedPreferred)
        }
        val activeAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        if (!activeAddr.isNullOrBlank()) {
            tryAdd(bonded.firstOrNull { it.address.equals(activeAddr, ignoreCase = true) })
        }
        for (saved in getSavedDevices()) {
            val hit = bonded.firstOrNull { it.address.equals(saved.address, ignoreCase = true) }
                ?: bonded.firstOrNull { it.name == saved.name }
            tryAdd(hit)
        }
        return result
    }

    private fun startAutoConnectForCandidates(
        btAdapter: BluetoothAdapter,
        preferredDevice: BluetoothDevice?,
    ): Boolean {
        val candidates = collectAutoReconnectCandidates(btAdapter, preferredDevice)
        if (candidates.isEmpty()) {
            log("[静默建连] 未找到可自动回连的已配对电脑（未配对或均已手动断开）")
            return false
        }
        val hadExistingHandles = gatt != null || standbyAutoGatts.isNotEmpty()
        closeStandbyAutoConnectGatts()
        val primary = candidates.first()
        currentDevice = primary
        log("[静默建连] 命中 ${candidates.size} 台已配对候选电脑，主等待=${primary.name ?: primary.address}")

        val launchCandidates = {
            connectGattInternal(primary, autoConnect = true)

            // 规避 Android 蓝牙栈 le_address_manager 与 le_impl 在毫秒级重入修改 Filter Accept List 时
            // 触发暂停/恢复协调缺陷、导致自动回连状态机滞留在 ConnectabilityState::DISARMED，
            // 多台待命设备必须按固定间隔错峰串行挂起。
            for (i in 1 until candidates.size) {
                val extra = candidates[i]
                val addrKey = extra.address.uppercase()
                val delayMs = i * STANDBY_STAGGER_DELAY_MS
                var standbyTask: Runnable? = null
                standbyTask = Runnable {
                    standbyTask?.let { pendingStandbyConnectRunnables.remove(it) }
                    if (isChannelReady || isInitializing || hasActivePairingInProgress() ||
                        adapter?.isEnabled != true || isManuallyDisconnected(addrKey) ||
                        gatt?.device?.address.equals(extra.address, ignoreCase = true) ||
                        standbyAutoGatts.containsKey(addrKey)
                    ) {
                        return@Runnable
                    }
                    val extraGatt = try {
                        extra.connectGatt(context, true, standbyGattCallback, BluetoothDevice.TRANSPORT_LE)
                    } catch (e: RuntimeException) {
                        log("[多设备待命] 为 ${extra.name ?: addrKey} 挂起 autoConnect=true 异常: ${e.message}")
                        null
                    }
                    if (extraGatt != null) {
                        standbyAutoGatts[addrKey] = extraGatt
                        log("[多设备待命] 已同步挂起底层 autoConnect=true 等待: ${extra.name ?: addrKey}")
                    }
                }
                pendingStandbyConnectRunnables.add(standbyTask)
                mainHandler.postDelayed(standbyTask, delayMs)
            }
        }

        if (hadExistingHandles) {
            closeGattSafely()
            notifyState("等待靠近自动回连...", primary)
            val startTask = Runnable {
                pendingAutoConnectStartRunnable = null
                if (!hasActivePairingInProgress() && adapter?.isEnabled == true &&
                    !isManuallyDisconnected(primary.address)
                ) {
                    launchCandidates()
                }
            }
            pendingAutoConnectStartRunnable = startTask
            mainHandler.postDelayed(startTask, GATT_CLEANUP_BUFFER_MS)
        } else {
            launchCandidates()
        }
        return true
    }

    private fun scheduleAutoReconnectForCandidates(delayMs: Long, preferredDevice: BluetoothDevice?) {
        cancelPendingReconnect()
        val runnable = Runnable {
            pendingReconnectRunnable = null
            if (hasActivePairingInProgress()) return@Runnable
            val btAdapter = adapter
            if (btAdapter == null || !btAdapter.isEnabled) {
                log("蓝牙未开启，暂停自动回连")
                notifyState("蓝牙已关闭", preferredDevice ?: currentDevice)
                return@Runnable
            }
            startAutoConnectForCandidates(btAdapter, preferredDevice)
        }
        pendingReconnectRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun closeGattSafely() {
        cancelPendingReconnect()
        cancelPendingConnectOrPair()
        cancelPendingAutoConnectStart()
        cancelL4Timers()
        cancelPriorityFallback()
        isHighPriorityActive = false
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
        isAckWriteInFlight = false
        pendingAckQueue.clear()
        incomingReassembler.reset()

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

    private fun boostConnectionPriorityIfNeeded(g: BluetoothGatt, chunkCount: Int) {
        if (isHighPriorityActive) {
            cancelPriorityFallback()
            return
        }
        if (chunkCount < HIGH_PRIORITY_MIN_CHUNKS) return
        cancelPriorityFallback()
        val ok = try {
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        } catch (e: RuntimeException) {
            log("[速率提速] 请求高优先级异常(${e.javaClass.simpleName}): ${e.message}")
            false
        }
        if (ok) {
            isHighPriorityActive = true
            log("[速率提速] 长文本共 $chunkCount 帧 (>= $HIGH_PRIORITY_MIN_CHUNKS)，已请求高优先级连接间隔 (HIGH)")
        } else {
            log("[速率提速] 请求高优先级返回 false，维持默认连接间隔")
        }
    }

    private fun schedulePriorityFallbackIfNeeded(g: BluetoothGatt) {
        if (!isHighPriorityActive || g !== gatt || isWriteInFlight() || queuedNextWriteText != null) {
            return
        }
        cancelPriorityFallback()
        val task = Runnable {
            priorityFallbackRunnable = null
            if (!isHighPriorityActive || g !== gatt || isWriteInFlight() || queuedNextWriteText != null) {
                return@Runnable
            }
            isHighPriorityActive = false
            try {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
                log("[速率提速] 5 秒内无新投送，已回退均衡连接间隔 (BALANCED)")
            } catch (e: RuntimeException) {
                log("[速率提速] 回退均衡连接间隔异常(${e.javaClass.simpleName}): ${e.message}")
            }
        }
        priorityFallbackRunnable = task
        mainHandler.postDelayed(task, HIGH_PRIORITY_FALLBACK_DELAY_MS)
    }

    private fun cancelPriorityFallback() {
        priorityFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        priorityFallbackRunnable = null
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
        val expectedTarget = queuedSendTargetAddress
        val actualAddr = gatt?.device?.address
        if (expectedTarget != null && actualAddr != null && !actualAddr.equals(expectedTarget, ignoreCase = true)) {
            log("[串行投送] 当前就绪设备 ($actualAddr) 与待发目标 ($expectedTarget) 不一致，清空旧待发任务防止误发")
            cancelQueuedSend()
            return
        }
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
        queuedSendTargetAddress = null
    }

    private fun cancelQueuedSendIfTargetMismatch(newTargetAddress: String) {
        val expected = queuedSendTargetAddress ?: return
        if (!expected.equals(newTargetAddress, ignoreCase = true)) {
            log("[串行投送] 切换目标设备 ($expected -> $newTargetAddress)，清空旧待发剪贴板任务")
            cancelQueuedSend()
        }
    }

    private fun cancelQueuedSendAndNotify(status: Int) {
        val pending = queuedSendText
        cancelQueuedSend()
        if (pending != null) {
            val byteLen = pending.toByteArray(Charsets.UTF_8).size
            mainHandler.post { listener.onMessageSent(pending, byteLen, false, status) }
        }
    }

    private fun isWriteInFlight(): Boolean =
        isAckWriteInFlight || pendingWriteText != null || writeQueue.isNotEmpty()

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

    private fun matchesPendingPairingDevice(device: BluetoothDevice): Boolean {
        val p = pendingPairing ?: return false
        val addrMatch = device.address.equals(p.address, ignoreCase = true)
        val nameMatch = !device.name.isNullOrEmpty() && p.name.isNotEmpty() && device.name == p.name
        return addrMatch || nameMatch
    }

    private fun matchesSavedOrActiveDevice(device: BluetoothDevice): Boolean {
        val target = currentDevice
        if (target != null && device.address.equals(target.address, ignoreCase = true)) {
            return true
        }
        val lastAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        if (lastAddr != null && device.address.equals(lastAddr, ignoreCase = true)) return true
        return SavedDeviceStore.loadAll(prefs).any { saved ->
            device.address.equals(saved.address, ignoreCase = true)
        }
    }

    private fun findBondedDeviceByAddress(btAdapter: BluetoothAdapter, address: String): BluetoothDevice? {
        val bonded = btAdapter.bondedDevices?.toList().orEmpty()
        return bonded.firstOrNull {
            it.address.equals(address, ignoreCase = true) && it.bondState == BluetoothDevice.BOND_BONDED
        }
    }

    private fun findLastBondedDevice(btAdapter: BluetoothAdapter): BluetoothDevice? {
        val lastAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        val lastName = prefs.getString(BleConstants.KEY_LAST_NAME, null)
        val bonded = btAdapter.bondedDevices?.toList().orEmpty()
        val byActive = bonded.firstOrNull { lastAddr != null && it.address.equals(lastAddr, ignoreCase = true) }
            ?: bonded.firstOrNull { lastName != null && it.name == lastName }
        if (byActive != null) return byActive

        for (saved in getSavedDevices()) {
            val hit = bonded.firstOrNull { it.address.equals(saved.address, ignoreCase = true) }
                ?: bonded.firstOrNull { it.name == saved.name }
            if (hit != null) return hit
        }
        return currentDevice?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }
    }

    private fun handleIncomingBytes(g: BluetoothGatt, bytes: ByteArray) {
        val result = incomingReassembler.feedFrame(bytes, SystemClock.uptimeMillis())
        when (result.status) {
            FrameReassembler.FeedStatus.IN_PROGRESS -> {
                if (result.chunkIndex == 0) {
                    log("[反向重组] 开始接收电脑分片消息 msgId=${result.msgId} (共 ${result.totalChunks} 帧)")
                    boostConnectionPriorityIfNeeded(g, result.totalChunks)
                }
            }
            FrameReassembler.FeedStatus.COMPLETED -> {
                if (result.totalChunks > 1) {
                    log("[反向重组] 收齐电脑完整消息 msgId=${result.msgId} (${result.totalChunks} 帧, ${result.payload.size} B)")
                }
                if (result.msgType == FrameCodec.MSG_TYPE_CLIPBOARD_TEXT) {
                    val text = result.payload.toString(Charsets.UTF_8)
                    val writeOk = listener.onClipboardTextReceived(result.msgId, text, result.payload.size)
                    sendReceiveAck(result.msgId, writeOk)
                } else if ((result.msgType.toInt() and 0xFF) in 0x10..0x1F) {
                    log("[BLE 信令] 收到电脑端控制消息 msgType=0x${"%02X".format(result.msgType)} (${result.payload.size} B)")
                    listener.onControlMessageReceived(result.msgType, result.payload)
                } else {
                    log("[反向重组] 忽略未知消息类型 msgType=${result.msgType}")
                }
                schedulePriorityFallbackIfNeeded(g)
            }
            FrameReassembler.FeedStatus.DROPPED_INVALID -> {
                log("[反向重组] 丢弃非法 Notify 帧 (rawLen=${bytes.size})")
            }
            FrameReassembler.FeedStatus.DROPPED_MISMATCH -> {
                log("[反向重组] 丢弃乱序或不匹配 Notify 帧 msgId=${result.msgId} chunk=${result.chunkIndex}/${result.totalChunks}")
            }
            FrameReassembler.FeedStatus.DROPPED_OVERFLOW -> {
                log("[反向重组] 电脑消息超过 16 KB 上限，已清空半包")
                schedulePriorityFallbackIfNeeded(g)
            }
        }
    }

    private fun sendReceiveAck(ackedMsgId: Int, writeOk: Boolean) {
        val g = gatt
        val ch = textCharacteristic
        if (g == null || ch == null || !isChannelReady()) {
            log("[反向回执] 通道未就绪，跳过发送回执 (ackedMsgId=$ackedMsgId)")
            return
        }
        val ackFrame = FrameCodec.encodeReceiveAck(
            ackedMsgId = ackedMsgId,
            ackFrameMsgId = allocateMsgId(),
            success = writeOk,
        )
        if (isWriteInFlight()) {
            pendingAckQueue.addLast(ackFrame)
            log("[反向回执] 当前有写入在途，回执帧已排队等待 (ackedMsgId=$ackedMsgId)")
            return
        }
        dispatchAckFrame(g, ch, ackFrame)
    }

    private fun flushPendingAckIfAny(): Boolean {
        if (isWriteInFlight() || pendingAckQueue.isEmpty()) return false
        val g = gatt ?: return false
        val ch = textCharacteristic ?: return false
        if (!isChannelReady()) {
            pendingAckQueue.clear()
            return false
        }
        val nextAck = pendingAckQueue.removeFirst()
        return dispatchAckFrame(g, ch, nextAck)
    }

    private fun dispatchAckFrame(
        g: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        ackFrame: ByteArray,
    ): Boolean {
        isAckWriteInFlight = true
        val status = writeCharacteristicCompat(g, ch, ackFrame)
        if (status != STATUS_SUCCESS) {
            isAckWriteInFlight = false
            log("[反向回执] 同步下发回执帧失败 (status=$status/${writeStatusName(status)})")
            if (isBrokenLinkWriteStatus(status)) {
                pendingAckQueue.clear()
                resetBrokenGattAndFallback(g)
            }
            return false
        }
        return true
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
        const val STATUS_PAYLOAD_TOO_LARGE = -104
        const val STATUS_PAYLOAD_EMPTY = -105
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
        // 底层蓝牙栈完成一次「暂停监听 → 改 Filter Accept List → 恢复监听」约 80~120 ms，
        // 为注销旧句柄与多台待命设备挂起统一留出 300 ms 错峰缓冲，避免状态机重入滞留 DISARMED。
        private const val GATT_CLEANUP_BUFFER_MS = 300L
        private const val STANDBY_STAGGER_DELAY_MS = 300L
        private const val SCAN_STALE_TIMEOUT_MS = 2000L
        private const val SCAN_PRUNE_CHECK_MS = 500L
        private const val MAX_INIT_RETRIES = 2
        private const val HIGH_PRIORITY_MIN_CHUNKS = 10
        private const val HIGH_PRIORITY_FALLBACK_DELAY_MS = 5000L

        private val AUTH_DESYNC_STATUS_CODES = setOf(5, 15, 137)

        private fun writeStatusName(status: Int): String = when (status) {
            STATUS_SUCCESS -> "SUCCESS"
            STATUS_ERROR_BLUETOOTH_NOT_ENABLED -> "ERROR_BLUETOOTH_NOT_ENABLED"
            STATUS_ERROR_DEVICE_NOT_CONNECTED -> "ERROR_DEVICE_NOT_CONNECTED"
            STATUS_ERROR_PROFILE_SERVICE_NOT_BOUND -> "ERROR_PROFILE_SERVICE_NOT_BOUND"
            STATUS_ERROR_GATT_WRITE_NOT_ALLOWED -> "ERROR_GATT_WRITE_NOT_ALLOWED"
            STATUS_ERROR_GATT_WRITE_REQUEST_BUSY -> "ERROR_GATT_WRITE_REQUEST_BUSY"
            STATUS_DEAD_OBJECT -> "DEAD_OBJECT"
            STATUS_PAYLOAD_TOO_LARGE -> "PAYLOAD_TOO_LARGE"
            STATUS_PAYLOAD_EMPTY -> "PAYLOAD_EMPTY"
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
