package com.seamless.interconnection

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class FrameCodecTest {

    @Test
    fun `single frame short utf8 message encodes big-endian header and decodes identically`() {
        val text = "Hello 无感互联 🚀"
        val payload = text.toByteArray(Charsets.UTF_8)

        val frames = FrameCodec.encodeMessage(payload, msgId = 0x1234, maxFrameBytes = 512)
        assertEquals(1, frames.size)

        val frame = frames[0]
        assertEquals(FrameCodec.HEADER_SIZE + payload.size, frame.size)
        assertEquals(0x01.toByte(), frame[0]) // version
        assertEquals(0x01.toByte(), frame[1]) // msgType
        assertEquals(0x12.toByte(), frame[2]) // msgId high
        assertEquals(0x34.toByte(), frame[3]) // msgId low
        assertEquals(0x00.toByte(), frame[4]) // chunkIndex high
        assertEquals(0x00.toByte(), frame[5]) // chunkIndex low
        assertEquals(0x00.toByte(), frame[6]) // totalChunks high
        assertEquals(0x01.toByte(), frame[7]) // totalChunks low

        val decoded = FrameCodec.decodeFrame(frame)
        assertNotNull(decoded)
        assertEquals(0x1234, decoded!!.msgId)
        assertEquals(0, decoded.chunkIndex)
        assertEquals(1, decoded.totalChunks)
        assertEquals(text, decoded.payload.toString(Charsets.UTF_8))
    }

    @Test
    fun `multi-frame utf8 chinese text splits cleanly across default MTU=23 and reassembles without garbling`() {
        val text = "无感互联跨包中文测试😀".repeat(60)
        val payload = text.toByteArray(Charsets.UTF_8)
        val maxFrame = FrameCodec.resolveMaxFrameBytes(currentMtu = 23)
        assertEquals(20, maxFrame)

        val frames = FrameCodec.encodeMessage(payload, msgId = 77, maxFrameBytes = maxFrame)
        assertTrue(frames.size > 100)

        val merged = ByteArrayOutputStream()
        for ((index, frame) in frames.withIndex()) {
            assertTrue(frame.size <= 20)
            val decoded = FrameCodec.decodeFrame(frame)
            assertNotNull(decoded)
            assertEquals(77, decoded!!.msgId)
            assertEquals(index, decoded.chunkIndex)
            assertEquals(frames.size, decoded.totalChunks)
            merged.write(decoded.payload)
        }
        assertArrayEquals(payload, merged.toByteArray())
        assertEquals(text, merged.toByteArray().toString(Charsets.UTF_8))
    }

    @Test
    fun `exact 16KB message succeeds and 16KB+1 or empty message is rejected`() {
        val exact16k = ByteArray(FrameCodec.MAX_MESSAGE_BYTES) { 'A'.code.toByte() }
        val maxFrame = FrameCodec.resolveMaxFrameBytes(currentMtu = 517)
        assertEquals(512, maxFrame)

        val frames = FrameCodec.encodeMessage(exact16k, msgId = 65535, maxFrameBytes = maxFrame)
        assertEquals(33, frames.size) // ceil(16384 / 504) = 33
        assertEquals(65535, FrameCodec.decodeFrame(frames.last())!!.msgId)
        assertEquals(32, FrameCodec.decodeFrame(frames.last())!!.chunkIndex)
        assertEquals(33, FrameCodec.decodeFrame(frames.last())!!.totalChunks)

        val over16k = ByteArray(FrameCodec.MAX_MESSAGE_BYTES + 1) { 'B'.code.toByte() }
        assertTrue(FrameCodec.encodeMessage(over16k, msgId = 1, maxFrameBytes = maxFrame).isEmpty())
        assertTrue(FrameCodec.encodeMessage(ByteArray(0), msgId = 1, maxFrameBytes = maxFrame).isEmpty())
    }

    @Test
    fun `decodeFrame rejects malformed headers`() {
        assertNull(FrameCodec.decodeFrame(byteArrayOf(0x01, 0x01, 0x00)))
        assertNull(FrameCodec.decodeFrame(byteArrayOf(0x02, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x41)))
        assertNull(FrameCodec.decodeFrame(byteArrayOf(0x01, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x41)))
        assertNull(FrameCodec.decodeFrame(byteArrayOf(0x01, 0x01, 0x00, 0x01, 0x00, 0x01, 0x00, 0x01, 0x41)))
        assertNull(FrameCodec.decodeFrame(byteArrayOf(0x01, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01)))
    }

    @Test
    fun `encodeReceiveAck produces 11-byte big-endian ack frame for success and failure`() {
        val ackOk = FrameCodec.encodeReceiveAck(ackedMsgId = 0xBEEF, ackFrameMsgId = 0x002A, success = true)
        assertEquals(FrameCodec.HEADER_SIZE + FrameCodec.ACK_PAYLOAD_SIZE, ackOk.size)
        val decodedOk = FrameCodec.decodeFrame(ackOk)
        assertNotNull(decodedOk)
        assertEquals(FrameCodec.MSG_TYPE_CLIPBOARD_ACK, decodedOk!!.msgType)
        assertEquals(0x002A, decodedOk.msgId)
        assertEquals(0, decodedOk.chunkIndex)
        assertEquals(1, decodedOk.totalChunks)
        assertArrayEquals(byteArrayOf(0xBE.toByte(), 0xEF.toByte(), 0x00), decodedOk.payload)

        val ackFail = FrameCodec.encodeReceiveAck(ackedMsgId = 0x0007, ackFrameMsgId = 0x002B, success = false)
        val decodedFail = FrameCodec.decodeFrame(ackFail)
        assertNotNull(decodedFail)
        assertArrayEquals(byteArrayOf(0x00, 0x07, 0x01), decodedFail!!.payload)
    }
}
