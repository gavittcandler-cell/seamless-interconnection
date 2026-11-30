package com.seamless.interconnection

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

/**
 * 下拉快捷设置磁贴（M2 范围：不做多态状态切换，仅提供固定可点击的剪贴板投送入口）。
 */
class SendClipboardTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.label = "投送剪贴板"
        tile.state = Tile.STATE_ACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val app = application as SeamlessApp
        app.recordLog("[磁贴点击] 收到快捷磁贴点击事件，拉起透明 Activity...")
        Log.i(TAG, "Tile clicked, launching ClipboardSendActivity")

        val intent = Intent(this, ClipboardSendActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    REQUEST_CODE_SEND,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (e: Exception) {
            app.recordLog("[磁贴点击] 拉起透明 Activity 异常: ${e.message}")
            Log.e(TAG, "Failed to start ClipboardSendActivity", e)
        }
    }

    companion object {
        private const val TAG = "SendClipboardTile"
        private const val REQUEST_CODE_SEND = 1001
    }
}
