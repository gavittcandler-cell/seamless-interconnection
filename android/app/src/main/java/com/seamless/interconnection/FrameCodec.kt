package com.seamless.interconnection

/**
 * M8 应用层 8 字节大端序分片协议编解码器（对齐 ADR 008）。
 *
 * 帧头结构（固定 8 字节，Big-Endian）：
 * - byte 0: version (0x01)
 * - byte 1: msgType (0x01 = UTF-8 剪贴板文本)
 * - byte 2..3: msgId (uint16, 0..65535)
 * - byte 4..5: chunkIndex (uint16, 从 0 开始)
 * - byte 6..7: totalChunks (uint16, >= 1)
 */
object FrameCodec {
    const val PROTOCOL_VERSION: Byte = 0x01
    const val MSG_TYPE_CLIPBOARD_TEXT: Byte = 0x01
    const val MSG_TYPE_CLIPBOARD_ACK: Byte = 0x02
    const val ACK_RESULT_SUCCESS: Byte = 0x00
    const val ACK_RESULT_WRITE_FAILED: Byte = 0x01
    const val ACK_PAYLOAD_SIZE: Int = 3
    const val HEADER_SIZE: Int = 8
    const val MAX_MESSAGE_BYTES: Int = 16 * 1024 // 16 KB (16,384 bytes)
    const val MAX_ANDROID_WRITE_BYTES: Int = 512

    data class DecodedFrame(
        val version: Byte,
        val msgType: Byte,
        val msgId: Int,
        val chunkIndex: Int,
        val totalChunks: Int,
        val payload: ByteArray,
    )

    /**
     * 计算单帧总字节数上限（受限于当前协商 MTU-3 与 Android 13+ 512 B 单次写入上限）。
     */
    fun resolveMaxFrameBytes(currentMtu: Int): Int {
        return minOf(currentMtu - 3, MAX_ANDROID_WRITE_BYTES).coerceAtLeast(20)
    }

    /**
     * 将 UTF-8 字节流按单帧上限切片并封装 8 字节大端序帧头。
     * 若消息为空、超过 16 KB 或 maxFrameBytes <= 8，返回空列表。
     */
    fun encodeMessage(
        payload: ByteArray,
        msgId: Int,
        maxFrameBytes: Int,
        msgType: Byte = MSG_TYPE_CLIPBOARD_TEXT,
    ): List<ByteArray> {
        if (payload.isEmpty() || payload.size > MAX_MESSAGE_BYTES) return emptyList()
        if (maxFrameBytes <= HEADER_SIZE) return emptyList()

        val maxChunkPayload = maxFrameBytes - HEADER_SIZE
        val totalChunks = (payload.size + maxChunkPayload - 1) / maxChunkPayload
        if (totalChunks <= 0 || totalChunks > 0xFFFF) return emptyList()

        val normalizedMsgId = msgId and 0xFFFF
        val frames = ArrayList<ByteArray>(totalChunks)
        var offset = 0
        for (chunkIndex in 0 until totalChunks) {
            val chunkLen = minOf(maxChunkPayload, payload.size - offset)
            val frame = ByteArray(HEADER_SIZE + chunkLen)
            frame[0] = PROTOCOL_VERSION
            frame[1] = msgType
            writeBe16(frame, 2, normalizedMsgId)
            writeBe16(frame, 4, chunkIndex)
            writeBe16(frame, 6, totalChunks)
            System.arraycopy(payload, offset, frame, HEADER_SIZE, chunkLen)
            frames.add(frame)
            offset += chunkLen
        }
        return frames
    }

    /**
     * 构造固定 11 字节的应用层接收回执帧（8 字节标准帧头 + 2 字节大端序 ackedMsgId + 1 字节 resultCode）。
     */
    fun encodeReceiveAck(
        ackedMsgId: Int,
        ackFrameMsgId: Int,
        success: Boolean,
    ): ByteArray {
        val frame = ByteArray(HEADER_SIZE + ACK_PAYLOAD_SIZE)
        frame[0] = PROTOCOL_VERSION
        frame[1] = MSG_TYPE_CLIPBOARD_ACK
        writeBe16(frame, 2, ackFrameMsgId and 0xFFFF)
        writeBe16(frame, 4, 0)
        writeBe16(frame, 6, 1)
        writeBe16(frame, HEADER_SIZE, ackedMsgId and 0xFFFF)
        frame[HEADER_SIZE + 2] = if (success) ACK_RESULT_SUCCESS else ACK_RESULT_WRITE_FAILED
        return frame
    }

    /**
     * 解析单帧 8 字节帧头与数据区；长度不足或字段非法返回 null。
     */
    fun decodeFrame(frame: ByteArray): DecodedFrame? {
        if (frame.size <= HEADER_SIZE) return null
        val version = frame[0]
        if (version != PROTOCOL_VERSION) return null
        val msgType = frame[1]
        val msgId = readBe16(frame, 2)
        val chunkIndex = readBe16(frame, 4)
        val totalChunks = readBe16(frame, 6)
        if (totalChunks <= 0 || chunkIndex >= totalChunks) return null
        val payload = frame.copyOfRange(HEADER_SIZE, frame.size)
        return DecodedFrame(
            version = version,
            msgType = msgType,
            msgId = msgId,
            chunkIndex = chunkIndex,
            totalChunks = totalChunks,
            payload = payload,
        )
    }

    private fun writeBe16(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 1] = (value and 0xFF).toByte()
    }

    private fun readBe16(src: ByteArray, offset: Int): Int {
        return ((src[offset].toInt() and 0xFF) shl 8) or (src[offset + 1].toInt() and 0xFF)
    }
}
