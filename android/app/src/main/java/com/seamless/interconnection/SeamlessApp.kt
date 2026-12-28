package com.seamless.interconnection

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class BleUiState(
    val stateText: String = "未连接",
    val deviceName: String? = null,
    val address: String? = null,
    val bondState: Int? = null,
    val mtu: Int? = null,
)

class SeamlessApp : Application(), BleClientListener, P2pTransferListener {

    lateinit var bleManager: BleClientManager
        private set

    lateinit var p2pManager: P2pTransferManager
        private set

    private val mainHandler = Handler(Looper.getMainLooper())

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val logHistory = ArrayDeque<String>()
    private var uiListener: BleClientListener? = null
    private var pendingSendResultCallback: ((Boolean, Int, String) -> Unit)? = null
    private var lastTileChannelReady: Boolean? = null

    var lastUiState: BleUiState = BleUiState()
        private set

    var lastDiscoveredDevices: List<DiscoveredDevice> = emptyList()
        private set

    var lastPendingPairing: PendingPairingState? = null
        private set

    override fun onCreate() {
        super.onCreate()
        bleManager = BleClientManager(applicationContext, this)
        bleManager.register()
        p2pManager = P2pTransferManager(applicationContext, this)
        recordLog("应用进程已初始化（专用 128-bit UUID + M10 P2P 自动通道）")
    }

    /**
     * 无感自动通道路由：
     * - <= 16 KB 纯文本走既有 BLE GATT 通道；
     * - > 16 KB 大文本、PNG 等图片、PDF/Word 等二进制文件自动切换 P2P 高速直连通道。
     */
    fun sendPayloadAutoChannel(payload: ClipboardPayload): Boolean {
        val channel = ContentFormatValidator.selectChannel(payload.kind, payload.bytes.size)
        return if (channel == ContentFormatValidator.TransferChannel.BLE) {
            val text = payload.bytes.toString(Charsets.UTF_8)
            recordLog("[通道自动切换] 命中 BLE 文本通道 (${payload.bytes.size} B)")
            bleManager.sendTextOrConnectAndSend(text)
        } else {
            recordLog(
                "[通道自动切换] 命中 P2P 高速通道: kind=${payload.kind}, " +
                    "mime=${payload.mimeType}, file=${payload.fileName} (${payload.bytes.size} B)",
            )
            p2pManager.sendContent(payload)
        }
    }

    fun attachUiListener(listener: BleClientListener?) {
        uiListener = listener
    }

    fun setPendingSendResultCallback(callback: ((Boolean, Int, String) -> Unit)?) {
        pendingSendResultCallback = callback
    }

    fun getLogSnapshot(): String = synchronized(logHistory) {
        logHistory.joinToString("\n") + if (logHistory.isNotEmpty()) "\n" else ""
    }

    fun clearLogs() {
        synchronized(logHistory) { logHistory.clear() }
    }

    fun recordLog(message: String) {
        val line = "[${timeFormat.format(Date())}] $message"
        Log.i("SeamlessBLE", message)
        synchronized(logHistory) {
            logHistory.addLast(line)
            while (logHistory.size > 200) {
                logHistory.removeFirst()
            }
        }
        uiListener?.onLog(line)
    }

    override fun onLog(message: String) {
        recordLog(message)
    }

    override fun onStateChanged(
        stateText: String,
        deviceName: String?,
        address: String?,
        bondState: Int?,
        mtu: Int?,
    ) {
        lastUiState = BleUiState(stateText, deviceName, address, bondState, mtu)
        val nowReady = bleManager.isChannelReady()
        if (lastTileChannelReady != nowReady) {
            lastTileChannelReady = nowReady
            SendClipboardTileService.requestRefresh(applicationContext)
            if (!nowReady) {
                p2pManager.onBleDisconnected()
            }
        }
        uiListener?.onStateChanged(stateText, deviceName, address, bondState, mtu)
    }

    override fun onControlMessageReceived(msgType: Byte, payload: ByteArray) {
        p2pManager.handleBleControlMessage(msgType, payload)
    }

    override fun onP2pLog(message: String) {
        recordLog(message)
    }

    override fun onSendBleControl(msgType: Byte, payload: ByteArray): Boolean {
        return bleManager.sendControlMessage(msgType, payload)
    }

    override fun onP2pContentReceived(
        kind: P2pProtocol.ContentKind,
        mimeType: String,
        fileName: String,
        bytes: ByteArray,
    ): P2pProtocol.TransferAck {
        return when (kind) {
            P2pProtocol.ContentKind.TEXT -> {
                val text = bytes.toString(Charsets.UTF_8)
                val ok = runOnMainSync { ClipboardHelper.writeText(applicationContext, text) }
                val preview = if (text.length > 20) text.take(20) + "…" else text
                if (ok) {
                    recordLog("[P2P][电脑 -> 手机] 长文本已写入剪贴板 (${bytes.size} B): $preview")
                    mainHandler.post {
                        Toast.makeText(applicationContext, "已收到电脑长文本: $preview", Toast.LENGTH_SHORT).show()
                    }
                    P2pProtocol.TransferAck(0, P2pProtocol.AckCode.SUCCESS, "clipboard")
                } else {
                    P2pProtocol.TransferAck(0, P2pProtocol.AckCode.WRITE_FAILED, "写入手机剪贴板失败")
                }
            }
            P2pProtocol.ContentKind.IMAGE -> {
                val ok = runOnMainSync { ClipboardHelper.writeImage(applicationContext, bytes, mimeType, fileName) }
                if (ok) {
                    recordLog("[P2P][电脑 -> 手机] 图片已保留到系统剪贴板 ($fileName, ${bytes.size} B)")
                    mainHandler.post {
                        Toast.makeText(applicationContext, "已收到电脑图片，可直接粘贴", Toast.LENGTH_SHORT).show()
                    }
                    P2pProtocol.TransferAck(0, P2pProtocol.AckCode.SUCCESS, "clipboard")
                } else {
                    P2pProtocol.TransferAck(0, P2pProtocol.AckCode.WRITE_FAILED, "图片写入手机剪贴板失败")
                }
            }
            P2pProtocol.ContentKind.FILE -> {
                val res = DownloadsFileSaver.saveToDownloads(applicationContext, fileName, mimeType, bytes)
                if (res.success) {
                    recordLog("[P2P][电脑 -> 手机] 文件已落盘到下载目录: ${res.displayName} (${bytes.size} B)")
                    mainHandler.post {
                        Toast.makeText(
                            applicationContext,
                            "已保存到下载目录: ${res.displayName}",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    P2pProtocol.TransferAck(0, P2pProtocol.AckCode.SUCCESS, res.displayName)
                } else {
                    recordLog("[P2P][电脑 -> 手机] 文件落盘失败: ${res.errorMessage}")
                    P2pProtocol.TransferAck(0, P2pProtocol.AckCode.WRITE_FAILED, res.errorMessage)
                }
            }
        }
    }

    override fun onP2pSendFinished(
        kind: P2pProtocol.ContentKind,
        fileName: String,
        byteLength: Int,
        success: Boolean,
        detail: String,
    ) {
        val kindTag = when (kind) {
            P2pProtocol.ContentKind.IMAGE -> "图片"
            P2pProtocol.ContentKind.TEXT -> "长文本"
            P2pProtocol.ContentKind.FILE -> "文件"
        }
        recordLog("[P2P][手机 -> 电脑] $kindTag $fileName ($byteLength B) ${if (success) "成功" else "失败"}: $detail")
        val toastText = if (success) {
            when (kind) {
                P2pProtocol.ContentKind.IMAGE -> "图片已投送到电脑剪贴板"
                P2pProtocol.ContentKind.TEXT -> "长文本已投送到电脑剪贴板"
                P2pProtocol.ContentKind.FILE -> "文件已投送到电脑下载目录: $fileName"
            }
        } else {
            "P2P 投送失败: $detail"
        }
        val fallbackCb = pendingSendResultCallback
        pendingSendResultCallback = null
        if (fallbackCb != null) {
            fallbackCb.invoke(success, if (success) 0 else -1, toastText)
        } else {
            Toast.makeText(applicationContext, toastText, Toast.LENGTH_SHORT).show()
        }
    }

    private fun runOnMainSync(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return block()
        }
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        mainHandler.post {
            try {
                result.set(block())
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return result.get()
    }

    override fun onDevicesUpdated(devices: List<DiscoveredDevice>) {
        lastDiscoveredDevices = devices
        uiListener?.onDevicesUpdated(devices)
    }

    override fun onPendingPairingChanged(pending: PendingPairingState?) {
        lastPendingPairing = pending
        uiListener?.onPendingPairingChanged(pending)
    }

    override fun onMessageReceived(text: String, byteLength: Int) {
        recordLog("[电脑 -> 手机] ($byteLength B): $text")
        uiListener?.onMessageReceived(text, byteLength)
    }

    override fun onClipboardTextReceived(msgId: Int, text: String, byteLength: Int): Boolean {
        val writeOk = ClipboardHelper.writeText(applicationContext, text)
        val preview = if (text.length > 20) text.take(20) + "…" else text
        if (writeOk) {
            recordLog("[电脑 -> 手机] 已写入剪贴板 (msgId=$msgId, $byteLength B): $preview")
            Toast.makeText(
                applicationContext,
                "已收到电脑剪贴板: $preview",
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            recordLog("[电脑 -> 手机] 写入系统剪贴板失败 (msgId=$msgId, $byteLength B): $preview")
        }
        uiListener?.onMessageReceived(text, byteLength)
        return writeOk
    }

    override fun onMessageSent(text: String, byteLength: Int, success: Boolean, status: Int) {
        val tag = if (success) "成功" else "失败(status=$status)"
        recordLog("[手机 -> 电脑] ($byteLength B) $tag: $text")
        val preview = if (text.length > 20) text.take(20) + "…" else text
        val toastText = if (success) {
            "投送成功: $preview"
        } else if (status == BleClientManager.STATUS_CONNECT_TIMEOUT) {
            "连接电脑超时，请检查电脑端服务"
        } else if (status == BleClientManager.STATUS_BLUETOOTH_OFF) {
            "蓝牙已关闭，投送已取消"
        } else if (status == BleClientManager.STATUS_PAYLOAD_TOO_LARGE) {
            "文本超过 16 KB 上限，暂不支持蓝牙投送"
        } else if (status == BleClientManager.STATUS_PAYLOAD_EMPTY) {
            "剪贴板为空"
        } else {
            "投送失败 (status=$status)，请检查电脑端服务"
        }
        val fallbackCb = pendingSendResultCallback
        pendingSendResultCallback = null
        if (fallbackCb != null) {
            Log.i("SeamlessApp", "Delivering send result to foreground fallback Activity: $toastText")
            fallbackCb.invoke(success, status, toastText)
        } else {
            Log.i("SeamlessApp", "Toast feedback (background/default): $toastText")
            Toast.makeText(applicationContext, toastText, Toast.LENGTH_SHORT).show()
        }
        uiListener?.onMessageSent(text, byteLength, success, status)
    }
}
