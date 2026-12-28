package com.seamless.interconnection

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

data class ClipboardPayload(
    val kind: P2pProtocol.ContentKind,
    val mimeType: String,
    val fileName: String,
    val bytes: ByteArray,
    val previewText: String,
)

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
     * 读取系统剪贴板最新一项，自动适配图片 URI、文件 URI 与文本内容。
     */
    fun readLatestContent(context: Context): ClipboardPayload? {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return null
        if (!cm.hasPrimaryClip()) return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val item = clip.getItemAt(0) ?: return null

        val uri = item.uri
        if (uri != null) {
            readFromUri(context, uri)?.let { return it }
        }

        val text = item.coerceToText(context)?.toString()?.takeIf { it.isNotEmpty() } ?: return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        val preview = if (text.length > 24) text.take(24) + "…" else text
        return ClipboardPayload(
            kind = P2pProtocol.ContentKind.TEXT,
            mimeType = "text/plain; charset=utf-8",
            fileName = "clipboard.txt",
            bytes = bytes,
            previewText = preview,
        )
    }

    /**
     * 从系统分享或剪贴板 content:// URI 读取图片/PDF/Word 等内容并完成格式校验。
     */
    fun readFromUri(context: Context, uri: Uri, hintMime: String? = null): ClipboardPayload? {
        val resolver = context.contentResolver
        val detectedMime = resolver.getType(uri) ?: hintMime ?: ""
        var displayName = ""
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        displayName = cursor.getString(idx) ?: ""
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (displayName.isBlank()) {
            displayName = uri.lastPathSegment?.substringAfterLast('/') ?: ""
        }

        val rawBytes = try {
            resolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > P2pProtocol.MAX_PAYLOAD_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        } ?: return null

        if (rawBytes.isEmpty()) return null

        val isImg = detectedMime.startsWith("image/", ignoreCase = true) ||
            ContentFormatValidator.isImageExtension(displayName)
        val declaredKind = if (isImg) P2pProtocol.ContentKind.IMAGE else P2pProtocol.ContentKind.FILE
        val fallbackName = if (isImg) "clipboard.png" else "shared_file.bin"
        val effectiveName = displayName.ifBlank { fallbackName }
        val validation = ContentFormatValidator.validate(declaredKind, detectedMime, effectiveName, rawBytes)
        if (!validation.valid) return null

        return ClipboardPayload(
            kind = validation.resolvedKind,
            mimeType = validation.resolvedMime,
            fileName = validation.sanitizedFileName,
            bytes = rawBytes,
            previewText = validation.sanitizedFileName,
        )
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

    /**
     * 将 PNG/JPEG/WebP 等图片保留在系统剪贴板中（通过应用私有缓存 + FileProvider content:// URI，
     * 不污染用户相册或下载目录，自动清理旧缓存图片）。
     */
    fun writeImage(
        context: Context,
        imageBytes: ByteArray,
        mimeType: String,
        fileName: String,
    ): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        return try {
            val cacheDir = File(context.cacheDir, "clipboard_images")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            // 仅保留最新一张，避免缓存膨胀
            cacheDir.listFiles()?.forEach { old ->
                try {
                    old.delete()
                } catch (_: Exception) {
                }
            }
            val ext = when {
                mimeType.contains("jpeg", ignoreCase = true) -> "jpg"
                mimeType.contains("webp", ignoreCase = true) -> "webp"
                mimeType.contains("gif", ignoreCase = true) -> "gif"
                mimeType.contains("bmp", ignoreCase = true) -> "bmp"
                else -> "png"
            }
            val safeBase = ContentFormatValidator.sanitizeFileName(fileName, "clipboard.$ext")
            val finalName = if (safeBase.contains('.')) safeBase else "$safeBase.$ext"
            val target = File(cacheDir, "${System.currentTimeMillis()}_$finalName")
            FileOutputStream(target).use { out ->
                out.write(imageBytes)
                out.flush()
            }
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, target)
            val clip = ClipData.newUri(context.contentResolver, "SeamlessImage", uri)
            cm.setPrimaryClip(clip)
            true
        } catch (_: Exception) {
            false
        }
    }
}
