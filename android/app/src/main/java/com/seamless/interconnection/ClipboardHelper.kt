package com.seamless.interconnection

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

object ClipboardHelper {
    /**
     * 严格只读取系统剪贴板最新一条文本（primaryClip 第 0 项）。
     * 注意：Android 10+ 要求调用方当前进程拥有窗口焦点，否则 primaryClip 可能返回 null。
     */
    fun readLatestText(context: Context): String? {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return null
        if (!cm.hasPrimaryClip()) return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val item = clip.getItemAt(0) ?: return null
        val text = item.coerceToText(context)?.toString()
        return text?.takeIf { it.isNotEmpty() }
    }

    /**
     * 将文本写入系统剪贴板；返回 true 表示调用成功，异常或服务不可用时返回 false。
     */
    fun writeText(context: Context, text: String): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        return try {
            cm.setPrimaryClip(ClipData.newPlainText("SeamlessClipboard", text))
            true
        } catch (_: Exception) {
            false
        }
    }
}
