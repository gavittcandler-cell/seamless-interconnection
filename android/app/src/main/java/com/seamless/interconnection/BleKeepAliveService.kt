package com.seamless.interconnection

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * M3a connectedDevice 前台保活服务：
 * - 维持应用进程处于前台进程优先级，避免降级为缓存进程而被冻结或回收；
 * - 启动后触发 BleClientManager 静默建连（幂等）；
 * - 兼容 Android 14/15 后台拉起限制：START_STICKY 重建时若无电池优化白名单则安全退出不崩溃。
 */
class BleKeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 兜底划卡/异常重建时系统直接恢复前台状态、仅走 onCreate() 未再回调 onStartCommand() 的场景
        if (hasBluetoothConnectPermission(this) && isIgnoringBatteryOptimizations(this)) {
            val app = application as SeamlessApp
            app.recordLog("[保活服务] Service.onCreate() 触发静默建连检查")
            Log.i(TAG, "onCreate(): triggering silent reconnect (whitelist + BT perm granted)")
            app.bleManager.reconnectLastBondedSilent()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as SeamlessApp
        val isStickyRestart = intent == null
        val trigger = intent?.getStringExtra(EXTRA_TRIGGER) ?: "START_STICKY重建"

        if (isStickyRestart) {
            val hasBtPerm = hasBluetoothConnectPermission(this)
            val hasBatteryWhitelist = isIgnoringBatteryOptimizations(this)
            if (!hasBtPerm || !hasBatteryWhitelist) {
                val msg = "[保活服务] START_STICKY 重建条件不满足 (蓝牙权限=$hasBtPerm, 电池白名单=$hasBatteryWhitelist)，不调用 startForeground()，安全退出"
                app.recordLog(msg)
                Log.w(TAG, msg)
                isRunning = false
                stopSelf()
                return START_NOT_STICKY
            }
        } else if (!hasBluetoothConnectPermission(this)) {
            val msg = "[保活服务] 入口($trigger)缺少 BLUETOOTH_CONNECT 权限，不调用 startForeground()，安全退出"
            app.recordLog(msg)
            Log.w(TAG, msg)
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }

        val promoted = promoteToForeground(trigger)
        if (!promoted) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }

        app.bleManager.reconnectLastBondedSilent()
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        (application as? SeamlessApp)?.recordLog("[保活服务] BleKeepAliveService 已销毁")
        Log.i(TAG, "BleKeepAliveService destroyed")
        super.onDestroy()
    }

    private fun promoteToForeground(trigger: String): Boolean {
        val app = application as SeamlessApp
        ensureNotificationChannel()
        val notification = buildNotification()
        return try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            val firstStart = !isRunning
            isRunning = true
            if (firstStart) {
                app.recordLog("[保活服务] 前台服务已启动（入口: $trigger）")
                Log.i(TAG, "Foreground service started via $trigger")
            } else {
                Log.d(TAG, "Foreground service already running (refreshed via $trigger)")
            }
            true
        } catch (e: Exception) {
            val msg = "[保活服务] startForeground() 失败（入口: $trigger）: ${e.javaClass.simpleName}: ${e.message}"
            app.recordLog(msg)
            Log.e(TAG, msg, e)
            false
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "跨设备无感互联保活",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持 BLE 剪贴板投送服务在后台随时可用"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openMainIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openMainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_send)
            .setContentTitle("无感互联服务运行中")
            .setContentText("点击下拉快捷磁贴即可投送剪贴板")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        private const val TAG = "BleKeepAliveService"
        private const val CHANNEL_ID = "seamless_keep_alive"
        private const val NOTIFICATION_ID = 2001
        private const val EXTRA_TRIGGER = "trigger"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun hasBluetoothConnectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }

        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            val pm = context.getSystemService(PowerManager::class.java) ?: return false
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }

        /**
         * 外部合法入口拉起前台服务的统一方法（幂等、带权限检查与异常兜底）。
         */
        fun startIfPermitted(context: Context, trigger: String): Boolean {
            if (!hasBluetoothConnectPermission(context)) {
                Log.w(TAG, "Skip starting foreground service ($trigger): missing BLUETOOTH_CONNECT")
                return false
            }
            val intent = Intent(context, BleKeepAliveService::class.java).apply {
                putExtra(EXTRA_TRIGGER, trigger)
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                Log.e(TAG, "startForegroundService failed ($trigger): ${e.message}", e)
                (context.applicationContext as? SeamlessApp)?.recordLog(
                    "[保活服务] 入口($trigger)拉起前台服务被拦截: ${e.javaClass.simpleName}"
                )
                false
            }
        }
    }
}
