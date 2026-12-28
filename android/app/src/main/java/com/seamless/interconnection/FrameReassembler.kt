package com.seamless.interconnection

import java.io.ByteArrayOutputStream

/**
 * 与 Windows 端 FrameReassembler 完全对称的单缓冲区按序帧重组器（对齐 ADR 008 / ADR 009）。
 */
class FrameReassembler(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    enum class FeedStatus {
        IN_PROGRESS,
        COMPLETED,
        DROPPED_INVALID,
        DROPPED_MISMATCH,
        DROPPED_OVERFLOW,
    }

    data class FeedResult(
        val status: FeedStatus,
        val msgType: Byte = 0,
        val msgId: Int = 0,
        val chunkIndex: Int = 0,
        val totalChunks: Int = 0,
        val payload: ByteArray = ByteArray(0),
    )

    private var active: Boolean = false
    private var activeMsgType: Byte = 0
    private var activeMsgId: Int = 0
    private var activeTotalChunks: Int = 0
    private var expectedChunkIndex: Int = 0
    private var lastActivityMs: Long = 0L
    private val buffer = ByteArrayOutputStream()

    fun hasActiveBuffer(): Boolean = active

    fun bufferedBytes(): Int = buffer.size()

    fun reset() {
        active = false
        activeMsgType = 0
        activeMsgId = 0
        activeTotalChunks = 0
        expectedChunkIndex = 0
        lastActivityMs = 0L
        buffer.reset()
    }

    fun feedFrame(frame: ByteArray, nowMs: Long): FeedResult {
        val decoded = FrameCodec.decodeFrame(frame)
            ?: return FeedResult(status = FeedStatus.DROPPED_INVALID)

        val chunkPayload = decoded.payload
        if (chunkPayload.isEmpty()) {
            return FeedResult(status = FeedStatus.DROPPED_INVALID)
        }

        // 超过半包超时时间时自动清理旧残包
        if (active && nowMs >= lastActivityMs && (nowMs - lastActivityMs) > timeoutMs) {
            reset()
        }

        // 首帧（chunkIndex == 0）无条件重置缓冲区，开启一条新消息
        if (decoded.chunkIndex == 0) {
            reset()
            if (chunkPayload.size > FrameCodec.MAX_MESSAGE_BYTES) {
                return FeedResult(
                    status = FeedStatus.DROPPED_OVERFLOW,
                    msgType = decoded.msgType,
                    msgId = decoded.msgId,
                    chunkIndex = decoded.chunkIndex,
                    totalChunks = decoded.totalChunks,
                )
            }
            active = true
            activeMsgType = decoded.msgType
            activeMsgId = decoded.msgId
            activeTotalChunks = decoded.totalChunks
            expectedChunkIndex = 1
            lastActivityMs = nowMs
            buffer.write(chunkPayload)

            if (activeTotalChunks == 1) {
                val complete = buffer.toByteArray()
                reset()
                return FeedResult(
                    status = FeedStatus.COMPLETED,
                    msgType = decoded.msgType,
                    msgId = decoded.msgId,
                    chunkIndex = decoded.chunkIndex,
                    totalChunks = decoded.totalChunks,
                    payload = complete,
                )
            }
            return FeedResult(
                status = FeedStatus.IN_PROGRESS,
                msgType = decoded.msgType,
                msgId = decoded.msgId,
                chunkIndex = decoded.chunkIndex,
                totalChunks = decoded.totalChunks,
            )
        }

        // 后续帧必须与当前活跃缓冲区的 msgId、msgType、totalChunks 及期望序号严格匹配
        if (!active ||
            decoded.msgId != activeMsgId ||
            decoded.msgType != activeMsgType ||
            decoded.totalChunks != activeTotalChunks ||
            decoded.chunkIndex != expectedChunkIndex
        ) {
            return FeedResult(
                status = FeedStatus.DROPPED_MISMATCH,
                msgType = decoded.msgType,
                msgId = decoded.msgId,
                chunkIndex = decoded.chunkIndex,
                totalChunks = decoded.totalChunks,
            )
        }

        if (buffer.size() + chunkPayload.size > FrameCodec.MAX_MESSAGE_BYTES) {
            reset()
            return FeedResult(
                status = FeedStatus.DROPPED_OVERFLOW,
                msgType = decoded.msgType,
                msgId = decoded.msgId,
                chunkIndex = decoded.chunkIndex,
                totalChunks = decoded.totalChunks,
            )
        }

        buffer.write(chunkPayload)
        expectedChunkIndex++
        lastActivityMs = nowMs

        if (expectedChunkIndex == activeTotalChunks) {
            val complete = buffer.toByteArray()
            reset()
            return FeedResult(
                status = FeedStatus.COMPLETED,
                msgType = decoded.msgType,
                msgId = decoded.msgId,
                chunkIndex = decoded.chunkIndex,
                totalChunks = decoded.totalChunks,
                payload = complete,
            )
        }

        return FeedResult(
            status = FeedStatus.IN_PROGRESS,
            msgType = decoded.msgType,
            msgId = decoded.msgId,
            chunkIndex = decoded.chunkIndex,
            totalChunks = decoded.totalChunks,
        )
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 5000L
    }
}
