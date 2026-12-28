package com.seamless.interconnection

import android.app.Application
import android.util.Log
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BleUiState(
    val stateText: String = "未连接",
    val deviceName: String? = null,
    val address: String? = null,
    val bondState: Int? = null,
    val mtu: Int? = null,
)

class SeamlessApp : Application(), BleClientListener {

    lateinit var bleManager: BleClientManager
        private set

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
        recordLog("应用进程已初始化（专用 128-bit UUID）")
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
        }
        uiListener?.onStateChanged(stateText, deviceName, address, bondState, mtu)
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
