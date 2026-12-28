package com.seamless.interconnection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameReassemblerTest {

    @Test
    fun `reassembles single frame, tiny MTU chinese text, and exact 16KB message`() {
        val reassembler = FrameReassembler(timeoutMs = 5000L)

        // 单帧短文本
        val shortText = "Hello 反向无感互联 🚀"
        val shortFrames = FrameCodec.encodeMessage(shortText.toByteArray(Charsets.UTF_8), msgId = 42, maxFrameBytes = 512)
        val rShort = reassembler.feedFrame(shortFrames[0], 1000L)
        assertEquals(FrameReassembler.FeedStatus.COMPLETED, rShort.status)
        assertEquals(42, rShort.msgId)
        assertEquals(shortText, rShort.payload.toString(Charsets.UTF_8))
        assertFalse(reassembler.hasActiveBuffer())

        // 默认 MTU=23 (单帧 20 B) 跨包中文零乱码
        val longCn = "电脑发送中文到手机跨包重组测试😀".repeat(45)
        val tinyFrames = FrameCodec.encodeMessage(longCn.toByteArray(Charsets.UTF_8), msgId = 100, maxFrameBytes = 20)
        assertTrue(tinyFrames.size > 100)
        var lastResult: FrameReassembler.FeedResult? = null
        for ((i, frame) in tinyFrames.withIndex()) {
            lastResult = reassembler.feedFrame(frame, 2000L + i * 10L)
            if (i + 1 < tinyFrames.size) {
                assertEquals(FrameReassembler.FeedStatus.IN_PROGRESS, lastResult.status)
            }
        }
        assertEquals(FrameReassembler.FeedStatus.COMPLETED, lastResult!!.status)
        assertEquals(longCn, lastResult.payload.toString(Charsets.UTF_8))

        // 恰好 16 KB (33 帧) 完整通过
        val exact16k = ByteArray(FrameCodec.MAX_MESSAGE_BYTES) { 'A'.code.toByte() }
        val frames16k = FrameCodec.encodeMessage(exact16k, msgId = 200, maxFrameBytes = 512)
        assertEquals(33, frames16k.size)
        for ((i, frame) in frames16k.withIndex()) {
            lastResult = reassembler.feedFrame(frame, 5000L + i)
        }
        assertEquals(FrameReassembler.FeedStatus.COMPLETED, lastResult!!.status)
        assertEquals(FrameCodec.MAX_MESSAGE_BYTES, lastResult.payload.size)
    }

    @Test
    fun `handles out-of-order frames, new message reset, 5s timeout, overflow, and explicit reset`() {
        val reassembler = FrameReassembler(timeoutMs = 5000L)

        val msgA = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val framesA = FrameCodec.encodeMessage(msgA.toByteArray(Charsets.UTF_8), msgId = 10, maxFrameBytes = 20)
        val msgB = "NEW_REVERSE_MESSAGE_HERE"
        val framesB = FrameCodec.encodeMessage(msgB.toByteArray(Charsets.UTF_8), msgId = 11, maxFrameBytes = 20)

        // 乱序与不同 msgId 干扰帧不影响当前重组
        assertEquals(FrameReassembler.FeedStatus.IN_PROGRESS, reassembler.feedFrame(framesA[0], 1000L).status)
        assertEquals(FrameReassembler.FeedStatus.DROPPED_MISMATCH, reassembler.feedFrame(framesA[2], 1010L).status)
        assertEquals(FrameReassembler.FeedStatus.DROPPED_MISMATCH, reassembler.feedFrame(framesB[1], 1020L).status)
        assertEquals(FrameReassembler.FeedStatus.IN_PROGRESS, reassembler.feedFrame(framesA[1], 1030L).status)
        val doneA = reassembler.feedFrame(framesA[2], 1040L)
        assertEquals(FrameReassembler.FeedStatus.COMPLETED, doneA.status)
        assertEquals(msgA, doneA.payload.toString(Charsets.UTF_8))

        // 新消息首帧覆盖未完成旧半包
        assertEquals(FrameReassembler.FeedStatus.IN_PROGRESS, reassembler.feedFrame(framesA[0], 2000L).status)
        assertEquals(FrameReassembler.FeedStatus.IN_PROGRESS, reassembler.feedFrame(framesB[0], 2500L).status)
        assertEquals(FrameReassembler.FeedStatus.DROPPED_MISMATCH, reassembler.feedFrame(framesA[1], 2510L).status)
        val doneB = reassembler.feedFrame(framesB[1], 2520L)
        assertEquals(FrameReassembler.FeedStatus.COMPLETED, doneB.status)
        assertEquals(msgB, doneB.payload.toString(Charsets.UTF_8))

        // 5 秒超时清理旧半包
        assertEquals(FrameReassembler.FeedStatus.IN_PROGRESS, reassembler.feedFrame(framesA[0], 10000L).status)
        assertEquals(FrameReassembler.FeedStatus.DROPPED_MISMATCH, reassembler.feedFrame(framesA[1], 15001L).status)
        assertFalse(reassembler.hasActiveBuffer())

        // 显式 reset 清理半包
        assertEquals(FrameReassembler.FeedStatus.IN_PROGRESS, reassembler.feedFrame(framesA[0], 20000L).status)
        reassembler.reset()
        assertFalse(reassembler.hasActiveBuffer())
        assertEquals(FrameReassembler.FeedStatus.DROPPED_MISMATCH, reassembler.feedFrame(framesA[1], 20050L).status)

        // 伪造超 16 KB 溢出帧清空半包
        val big0 = ByteArray(FrameCodec.HEADER_SIZE + 10000) { 'X'.code.toByte() }.apply {
            this[0] = FrameCodec.PROTOCOL_VERSION
            this[1] = FrameCodec.MSG_TYPE_CLIPBOARD_TEXT
            this[2] = 0x00; this[3] = 0x09
            this[4] = 0x00; this[5] = 0x00
            this[6] = 0x00; this[7] = 0x02
        }
        val big1 = ByteArray(FrameCodec.HEADER_SIZE + 7000) { 'Y'.code.toByte() }.apply {
            this[0] = FrameCodec.PROTOCOL_VERSION
            this[1] = FrameCodec.MSG_TYPE_CLIPBOARD_TEXT
            this[2] = 0x00; this[3] = 0x09
            this[4] = 0x00; this[5] = 0x01
            this[6] = 0x00; this[7] = 0x02
        }
        assertEquals(FrameReassembler.FeedStatus.IN_PROGRESS, reassembler.feedFrame(big0, 30000L).status)
        assertEquals(FrameReassembler.FeedStatus.DROPPED_OVERFLOW, reassembler.feedFrame(big1, 30010L).status)
        assertFalse(reassembler.hasActiveBuffer())
    }
}
