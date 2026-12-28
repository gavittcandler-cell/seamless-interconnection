package com.seamless.interconnection

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat

/**
 * 透明无感 Activity：
 * 由快捷设置磁贴 (TileService) 拉起，在拿到窗口焦点的瞬间读取最新一条剪贴板文本并通过 BLE 投送。
 * - 若系统已允许本应用通知：发起写入后立即关闭（零触摸遮挡），由 SeamlessApp 在异步回执后弹 Toast。
 * - 若未允许本应用通知（降级模式）：短暂保持前台等待异步回执（约 100~300 ms，上限 1.5 s），
 *   在前台直接弹出成功/失败 Toast 后立即关闭，避免被 Android 13+ NotificationService 静默拦截。
 */
class ClipboardSendActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var handled = false
    private var waitingForFallbackResult = false

    private val focusTimeout = Runnable {
        if (!handled) {
            handled = true
            val app = application as SeamlessApp
            app.recordLog("[磁贴投送] 等待窗口焦点超时，自动关闭透明 Activity")
            Log.w(TAG, "Timed out waiting for window focus")
            Toast.makeText(this, "未能获取剪贴板焦点，请重试", Toast.LENGTH_SHORT).show()
            finishSilently()
        }
    }

    private val resultTimeout = Runnable {
        if (waitingForFallbackResult) {
            waitingForFallbackResult = false
            val app = application as SeamlessApp
            app.setPendingSendResultCallback(null)
            app.recordLog("[磁贴投送][降级模式] 等待电脑回执超时，自动关闭透明 Activity")
            Log.w(TAG, "Timed out waiting for BLE write callback in fallback mode")
            Toast.makeText(this, "投送超时，请检查电脑连接", Toast.LENGTH_SHORT).show()
            finishSilently()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as SeamlessApp
        if (intent?.action == Intent.ACTION_SEND) {
            handled = true
            app.recordLog("[系统分享投送] 收到外部文件/图片/文本分享，自动选择传输通道...")
            performSharedIntentSend(intent)
            return
        }
        app.recordLog("[磁贴投送] 透明 Activity 已启动，等待获取窗口焦点...")
        handler.postDelayed(focusTimeout, 2000L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        handler.removeCallbacks(focusTimeout)

        // 稍等 50ms 确保 MIUI/HyperOS 窗口焦点完全提交后再读取剪贴板
        window.decorView.postDelayed({
            performClipboardSend()
        }, 50L)
    }

    override fun onDestroy() {
        handler.removeCallbacks(focusTimeout)
        handler.removeCallbacks(resultTimeout)
        if (waitingForFallbackResult) {
            waitingForFallbackResult = false
            (application as SeamlessApp).setPendingSendResultCallback(null)
        }
        super.onDestroy()
    }

    private fun performSharedIntentSend(shareIntent: Intent) {
        val app = application as SeamlessApp
        val sharedUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shareIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            shareIntent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        val payload = if (sharedUri != null) {
            ClipboardHelper.readFromUri(this, sharedUri, shareIntent.type)
        } else {
            val sharedText = shareIntent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotEmpty() }
            sharedText?.let { t ->
                ClipboardPayload(
                    kind = P2pProtocol.ContentKind.TEXT,
                    mimeType = "text/plain; charset=utf-8",
                    fileName = "shared.txt",
                    bytes = t.toByteArray(Charsets.UTF_8),
                    previewText = if (t.length > 24) t.take(24) + "…" else t,
                )
            }
        }
        if (payload == null) {
            Toast.makeText(this, "分享内容无效或格式校验未通过", Toast.LENGTH_SHORT).show()
            finishSilently()
            return
        }
        dispatchPayload(app, payload)
    }

    private fun performClipboardSend() {
        val app = application as SeamlessApp
        val payload = ClipboardHelper.readLatestContent(this)
        if (payload == null) {
            app.recordLog("[磁贴投送] 剪贴板为空或读取受限（primaryClip=null）")
            Log.w(TAG, "Clipboard is empty or null")
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
            finishSilently()
            return
        }
        dispatchPayload(app, payload)
    }

    private fun dispatchPayload(app: SeamlessApp, payload: ClipboardPayload) {
        val byteLen = payload.bytes.size
        app.recordLog("[磁贴投送] 已读取内容 (${payload.kind}, $byteLen B): ${payload.previewText}")
        Log.i(TAG, "Read payload (${payload.kind}, $byteLen B): ${payload.previewText}")

        val isP2p = ContentFormatValidator.selectChannel(payload.kind, byteLen) ==
            ContentFormatValidator.TransferChannel.P2P
        val needConnectFirst = !app.bleManager.isChannelReady()
        val notificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        if (notificationsEnabled || isP2p) {
            // 默认最优路径：立即关闭透明窗口（零触摸遮挡），由 SeamlessApp 在传输完成后异步弹 Toast
            app.setPendingSendResultCallback(null)
            val accepted = app.sendPayloadAutoChannel(payload)
            if (!accepted) {
                val msg = if (!app.bleManager.isBluetoothEnabled()) {
                    "蓝牙未开启，无法投送"
                } else if (!app.bleManager.isChannelReady() && isP2p) {
                    "请先连接电脑蓝牙后再投送图片/文件"
                } else {
                    "未配对电脑，请先在主界面配对"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            } else if (isP2p) {
                Toast.makeText(this, "正在通过高速通道投送: ${payload.previewText}", Toast.LENGTH_SHORT).show()
            }
            finishSilently()
        } else {
            // 降级路径：无通知权限，在前台等待建连及 Windows 异步回执后弹 Toast 再关闭
            waitingForFallbackResult = true
            val timeoutMs = if (needConnectFirst) 6000L else 1500L
            app.recordLog("[磁贴投送] 未开启通知权限，启用降级模式（前台等待回执，上限 ${timeoutMs}ms）")
            Log.i(TAG, "Notifications disabled, waiting in foreground fallback mode (timeout=${timeoutMs}ms)")
            app.setPendingSendResultCallback { _, _, toastText ->
                if (!waitingForFallbackResult) return@setPendingSendResultCallback
                waitingForFallbackResult = false
                handler.removeCallbacks(resultTimeout)
                Log.i(TAG, "Fallback foreground Toast: $toastText")
                Toast.makeText(this, toastText, Toast.LENGTH_SHORT).show()
                finishSilently()
            }
            handler.postDelayed(resultTimeout, timeoutMs)

            val accepted = app.sendPayloadAutoChannel(payload)
            if (!accepted) {
                waitingForFallbackResult = false
                handler.removeCallbacks(resultTimeout)
                app.setPendingSendResultCallback(null)
                val msg = if (!app.bleManager.isBluetoothEnabled()) {
                    "蓝牙未开启，无法投送"
                } else {
                    "未配对电脑，请先在主界面配对"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                finishSilently()
            }
        }
    }

    private fun finishSilently() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val TAG = "ClipboardSendActivity"
    }
}
