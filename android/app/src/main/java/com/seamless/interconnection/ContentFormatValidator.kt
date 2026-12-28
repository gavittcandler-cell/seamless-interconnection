package com.seamless.interconnection

import java.security.MessageDigest
import java.util.Locale

/**
 * M10 跨平台传输内容格式校验、魔数探测、文件名清理与通道自动选择逻辑（与 Windows 端对称）。
 */
object ContentFormatValidator {

    enum class TransferChannel {
        BLE,
        P2P,
    }

    data class ValidationResult(
        val valid: Boolean,
        val resolvedKind: P2pProtocol.ContentKind,
        val resolvedMime: String,
        val sanitizedFileName: String,
        val errorMessage: String = "",
    )

    /**
     * 传输通道自动切换策略：
     * - <= 16 KB 纯文本走既有 BLE 通道（零额外建连开销）；
     * - > 16 KB 大文本、PNG/JPEG 等图片、PDF/Word 等二进制文件自动切换 P2P 高速通道。
     */
    fun selectChannel(kind: P2pProtocol.ContentKind, payloadBytes: Int): TransferChannel {
        return if (kind == P2pProtocol.ContentKind.TEXT &&
            payloadBytes > 0 &&
            payloadBytes <= FrameCodec.MAX_MESSAGE_BYTES
        ) {
            TransferChannel.BLE
        } else {
            TransferChannel.P2P
        }
    }

    fun computeSha256(data: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(data)
    }

    fun sanitizeFileName(rawName: String, fallbackName: String): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\')
        val sb = StringBuilder(base.length)
        for (ch in base) {
            val c = ch.code
            if (c < 0x20 || ch in "<>:\"/\\|?*") {
                sb.append('_')
            } else {
                sb.append(ch)
            }
        }
        var clean = sb.toString().trim { it == ' ' || it == '.' }
        if (clean.isEmpty() || clean == "." || clean == "..") {
            return fallbackName
        }
        if (clean.length > 180) {
            val dot = clean.lastIndexOf('.')
            clean = if (dot > 0 && clean.length - dot <= 16) {
                clean.substring(0, 180 - (clean.length - dot)) + clean.substring(dot)
            } else {
                clean.substring(0, 180)
            }
        }
        return clean
    }

    fun isImageExtension(fileName: String): Boolean {
        val ext = extractExtensionLower(fileName)
        return ext in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
    }

    fun inferMimeFromExtension(fileName: String): String {
        return when (extractExtensionLower(fileName)) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "pdf" -> "application/pdf"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "doc" -> "application/msword"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "xls" -> "application/vnd.ms-excel"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "ppt" -> "application/vnd.ms-powerpoint"
            "zip" -> "application/zip"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    fun validate(
        declaredKind: P2pProtocol.ContentKind,
        declaredMime: String,
        declaredFileName: String,
        data: ByteArray,
    ): ValidationResult {
        if (data.isEmpty()) {
            return ValidationResult(false, declaredKind, declaredMime, declaredFileName, "传输内容为空")
        }
        if (data.size.toLong() > P2pProtocol.MAX_PAYLOAD_BYTES) {
            return ValidationResult(false, declaredKind, declaredMime, declaredFileName, "传输内容超过 100 MB 上限")
        }

        val lowerMime = declaredMime.lowercase(Locale.US)
        val ext = extractExtensionLower(declaredFileName)

        if (declaredKind == P2pProtocol.ContentKind.TEXT) {
            if (!isValidUtf8(data)) {
                return ValidationResult(false, declaredKind, declaredMime, declaredFileName, "文本内容包含非法 UTF-8 编码")
            }
            return ValidationResult(
                valid = true,
                resolvedKind = P2pProtocol.ContentKind.TEXT,
                resolvedMime = "text/plain; charset=utf-8",
                sanitizedFileName = sanitizeFileName(declaredFileName, "clipboard.txt"),
            )
        }

        val magicImgMime = detectImageMimeByMagic(data)
        if (declaredKind == P2pProtocol.ContentKind.IMAGE) {
            if (magicImgMime == null) {
                return ValidationResult(
                    false,
                    declaredKind,
                    declaredMime,
                    declaredFileName,
                    "图片格式校验失败（魔数不匹配 PNG/JPEG/WebP/GIF/BMP）",
                )
            }
            val fallbackExt = when (magicImgMime) {
                "image/jpeg" -> "jpg"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "image/bmp" -> "bmp"
                else -> "png"
            }
            return ValidationResult(
                valid = true,
                resolvedKind = P2pProtocol.ContentKind.IMAGE,
                resolvedMime = magicImgMime,
                sanitizedFileName = sanitizeFileName(declaredFileName, "clipboard.$fallbackExt"),
            )
        }

        // FILE 若实际是标准图片，仍归类为 IMAGE 以保留在剪贴板中
        if (magicImgMime != null && (lowerMime.startsWith("image/") || isImageExtension(declaredFileName))) {
            return ValidationResult(
                valid = true,
                resolvedKind = P2pProtocol.ContentKind.IMAGE,
                resolvedMime = magicImgMime,
                sanitizedFileName = sanitizeFileName(declaredFileName, "image.png"),
            )
        }

        val resolvedMime = when {
            ext == "pdf" || lowerMime == "application/pdf" -> {
                if (!isPdfMagic(data)) {
                    return ValidationResult(
                        false,
                        declaredKind,
                        declaredMime,
                        declaredFileName,
                        "PDF 文件头校验失败（缺少 %PDF- 签名）",
                    )
                }
                "application/pdf"
            }
            ext in setOf("docx", "xlsx", "pptx", "zip") ||
                lowerMime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ||
                lowerMime == "application/zip" -> {
                if (!isZipMagic(data)) {
                    return ValidationResult(
                        false,
                        declaredKind,
                        declaredMime,
                        declaredFileName,
                        "Office/ZIP 文件头校验失败（缺少 PK 签名）",
                    )
                }
                declaredMime.ifBlank { inferMimeFromExtension(declaredFileName) }
            }
            ext in setOf("doc", "xls", "ppt") || lowerMime == "application/msword" -> {
                val isRtf = data.size >= 5 &&
                    data[0] == '{'.code.toByte() &&
                    data[1] == '\\'.code.toByte() &&
                    data[2] == 'r'.code.toByte() &&
                    data[3] == 't'.code.toByte() &&
                    data[4] == 'f'.code.toByte()
                if (!isOle2Magic(data) && !isRtf && !isZipMagic(data)) {
                    return ValidationResult(
                        false,
                        declaredKind,
                        declaredMime,
                        declaredFileName,
                        "Word (.doc) 文件头校验失败",
                    )
                }
                declaredMime.ifBlank { inferMimeFromExtension(declaredFileName) }
            }
            else -> declaredMime.ifBlank { inferMimeFromExtension(declaredFileName) }
        }

        return ValidationResult(
            valid = true,
            resolvedKind = P2pProtocol.ContentKind.FILE,
            resolvedMime = resolvedMime,
            sanitizedFileName = sanitizeFileName(declaredFileName, "received_file.bin"),
        )
    }

    private fun extractExtensionLower(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot < 0 || dot + 1 >= fileName.length) return ""
        return fileName.substring(dot + 1).lowercase(Locale.US)
    }

    private fun hasPrefix(data: ByteArray, sig: ByteArray): Boolean {
        if (data.size < sig.size) return false
        for (i in sig.indices) {
            if (data[i] != sig[i]) return false
        }
        return true
    }

    private fun detectImageMimeByMagic(data: ByteArray): String? {
        if (hasPrefix(data, PNG_SIG)) return "image/png"
        if (hasPrefix(data, JPEG_SIG)) return "image/jpeg"
        if (data.size >= 12 &&
            data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() &&
            data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
            data[8] == 'W'.code.toByte() && data[9] == 'E'.code.toByte() &&
            data[10] == 'B'.code.toByte() && data[11] == 'P'.code.toByte()
        ) return "image/webp"
        if (hasPrefix(data, GIF87_SIG) || hasPrefix(data, GIF89_SIG)) return "image/gif"
        if (data.size >= 2 && data[0] == 'B'.code.toByte() && data[1] == 'M'.code.toByte()) return "image/bmp"
        return null
    }

    private fun isPdfMagic(data: ByteArray): Boolean {
        val limit = minOf(data.size, 1024)
        if (limit < 5) return false
        for (i in 0..limit - 5) {
            if (data[i] == '%'.code.toByte() &&
                data[i + 1] == 'P'.code.toByte() &&
                data[i + 2] == 'D'.code.toByte() &&
                data[i + 3] == 'F'.code.toByte() &&
                data[i + 4] == '-'.code.toByte()
            ) return true
        }
        return false
    }

    private fun isZipMagic(data: ByteArray): Boolean =
        hasPrefix(data, ZIP_PK34) || hasPrefix(data, ZIP_PK56)

    private fun isOle2Magic(data: ByteArray): Boolean = hasPrefix(data, OLE2_SIG)

    private fun isValidUtf8(data: ByteArray): Boolean {
        var i = 0
        val n = data.size
        while (i < n) {
            val c = data[i].toInt() and 0xFF
            when {
                c <= 0x7F -> i++
                (c and 0xE0) == 0xC0 -> {
                    if (i + 1 >= n || (data[i + 1].toInt() and 0xC0) != 0x80 || c < 0xC2) return false
                    i += 2
                }
                (c and 0xF0) == 0xE0 -> {
                    if (i + 2 >= n || (data[i + 1].toInt() and 0xC0) != 0x80 ||
                        (data[i + 2].toInt() and 0xC0) != 0x80
                    ) return false
                    val b1 = data[i + 1].toInt() and 0xFF
                    if (c == 0xE0 && b1 < 0xA0) return false
                    if (c == 0xED && b1 >= 0xA0) return false
                    i += 3
                }
                (c and 0xF8) == 0xF0 -> {
                    if (i + 3 >= n || (data[i + 1].toInt() and 0xC0) != 0x80 ||
                        (data[i + 2].toInt() and 0xC0) != 0x80 ||
                        (data[i + 3].toInt() and 0xC0) != 0x80
                    ) return false
                    val b1 = data[i + 1].toInt() and 0xFF
                    if (c == 0xF0 && b1 < 0x90) return false
                    if (c > 0xF4 || (c == 0xF4 && b1 > 0x8F)) return false
                    i += 4
                }
                else -> return false
            }
        }
        return true
    }

    private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val JPEG_SIG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val GIF87_SIG = "GIF87a".toByteArray(Charsets.US_ASCII)
    private val GIF89_SIG = "GIF89a".toByteArray(Charsets.US_ASCII)
    private val ZIP_PK34 = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    private val ZIP_PK56 = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
    private val OLE2_SIG = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
    )
}
