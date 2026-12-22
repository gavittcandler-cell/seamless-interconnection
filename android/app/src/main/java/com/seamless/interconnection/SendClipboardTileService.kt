package com.seamless.interconnection

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import java.lang.ref.WeakReference

/**
 * 下拉快捷设置磁贴（M8：按通道就绪态显示高亮/暗淡，长按通过标准 Intent 打开主界面）。
 */
class SendClipboardTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        activeInstance = WeakReference(this)
        syncTileState()
    }

    override fun onStopListening() {
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        super.onStopListening()
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val app = application as SeamlessApp
        val ready = app.bleManager.isChannelReady()
        tile.label = "投送剪贴板"
        tile.state = if (ready) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val app = application as SeamlessApp

        if (!BleKeepAliveService.hasBluetoothConnectPermission(this)) {
            app.recordLog("[磁贴点击] 未授予蓝牙权限，不拉起前台服务，跳转主界面引导授权")
            Log.w(TAG, "Tile clicked without BLUETOOTH_CONNECT, launching MainActivity")
            val mainIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(MainActivity.EXTRA_REQUEST_BLE_PERMISSION, true)
            }
            launchActivityAndCollapse(mainIntent, REQUEST_CODE_MAIN, app)
            return
        }

        BleKeepAliveService.startIfPermitted(this, "快捷磁贴")
        app.recordLog("[磁贴点击] 收到快捷磁贴点击事件，拉起透明 Activity...")
        Log.i(TAG, "Tile clicked, launching ClipboardSendActivity")

        val intent = Intent(this, ClipboardSendActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        launchActivityAndCollapse(intent, REQUEST_CODE_SEND, app)
    }

    private fun launchActivityAndCollapse(intent: Intent, requestCode: Int, app: SeamlessApp) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (e: Exception) {
            app.recordLog("[磁贴点击] 拉起目标 Activity 异常: ${e.message}")
            Log.e(TAG, "Failed to start activity from tile", e)
        }
    }

    companion object {
        private const val TAG = "SendClipboardTile"
        private const val REQUEST_CODE_SEND = 1001
        private const val REQUEST_CODE_MAIN = 1002
        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile
        private var activeInstance: WeakReference<SendClipboardTileService>? = null

        fun requestRefresh(context: Context) {
            val active = activeInstance?.get()
            if (active != null) {
                mainHandler.post { activeInstance?.get()?.syncTileState() }
            }
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, SendClipboardTileService::class.java),
                )
            } catch (e: Exception) {
                Log.w(TAG, "requestListeningState failed: ${e.message}")
            }
        }
    }
}
