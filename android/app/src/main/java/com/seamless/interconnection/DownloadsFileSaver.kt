package com.seamless.interconnection

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream

/**
 * 将二进制文件（PDF、Word 等）默认落盘到 Android 系统「下载 (Download)」目录：
 * - Android 10+ (API 29+)：使用 MediaStore.Downloads（免存储权限、Scoped Storage 合规）；
 * - Android 9 (API 28)：写入 Environment.DIRECTORY_DOWNLOADS。
 */
object DownloadsFileSaver {

    data class SaveResult(
        val success: Boolean,
        val displayName: String = "",
        val errorMessage: String = "",
    )

    fun saveToDownloads(
        context: Context,
        rawFileName: String,
        mimeType: String,
        data: ByteArray,
    ): SaveResult {
        val safeName = ContentFormatValidator.sanitizeFileName(rawFileName, "received_file.bin")
        val resolvedMime = mimeType.ifBlank { ContentFormatValidator.inferMimeFromExtension(safeName) }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStore(context, safeName, resolvedMime, data)
        } else {
            saveLegacyDownloads(safeName, data)
        }
    }

    private fun saveViaMediaStore(
        context: Context,
        fileName: String,
        mimeType: String,
        data: ByteArray,
    ): SaveResult {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            return SaveResult(false, errorMessage = "创建下载记录失败: ${e.message}")
        } ?: return SaveResult(false, errorMessage = "无法在下载目录创建文件")

        return try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(data)
                out.flush()
            } ?: throw IllegalStateException("openOutputStream returned null")

            val doneValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            SaveResult(true, displayName = fileName)
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            SaveResult(false, errorMessage = "写入下载目录失败: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacyDownloads(fileName: String, data: ByteArray): SaveResult {
        return try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val target = resolveUniqueFile(dir, fileName)
            val part = File(dir, "${target.name}.seamless.part")
            FileOutputStream(part).use { out ->
                out.write(data)
                out.flush()
            }
            if (!part.renameTo(target)) {
                part.delete()
                return SaveResult(false, errorMessage = "提交下载文件失败")
            }
            SaveResult(true, displayName = target.name)
        } catch (e: Exception) {
            SaveResult(false, errorMessage = "写入下载目录失败: ${e.message}")
        }
    }

    internal fun resolveUniqueFile(dir: File, fileName: String): File {
        val initial = File(dir, fileName)
        if (!initial.exists()) return initial
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        for (i in 1..9999) {
            val candidate = File(dir, "$stem ($i)$ext")
            if (!candidate.exists()) return candidate
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}$ext")
    }
}
