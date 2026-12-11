package com.seamless.interconnection

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * M3a 开机自启广播接收器：
 * - 具备 BLUETOOTH_CONNECT 权限时，拉起 connectedDevice 前台服务并静默建连；
 * - 未具备权限时，静默跳过，不打扰用户。
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as? SeamlessApp
        if (!BleKeepAliveService.hasBluetoothConnectPermission(context)) {
            Log.i(TAG, "BOOT_COMPLETED received without BLUETOOTH_CONNECT, skipping silently")
            app?.recordLog("[开机自启] 未授予蓝牙权限，静默跳过")
            return
        }
        Log.i(TAG, "BOOT_COMPLETED received, starting BleKeepAliveService")
        app?.recordLog("[开机自启] 收到 BOOT_COMPLETED 广播，拉起前台保活服务...")
        BleKeepAliveService.startIfPermitted(context, "BOOT_COMPLETED")
    }

    companion object {
        private const val TAG = "BootCompletedReceiver"
    }
}
