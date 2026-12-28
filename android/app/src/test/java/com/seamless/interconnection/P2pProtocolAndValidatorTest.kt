package com.seamless.interconnection

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pProtocolAndValidatorTest {

    @Test
    fun p2pSignalingEncodeDecodeRoundTrip() {
        val req = P2pProtocol.P2pRequest(requestId = 77, flags = 0x01)
        val reqBytes = P2pProtocol.encodeRequest(req)
        val decodedReq = P2pProtocol.decodeRequest(reqBytes)
        assertNotNull(decodedReq)
        assertEquals(77, decodedReq!!.requestId)
        assertEquals(0x01.toByte(), decodedReq.flags)

        val token = ByteArray(P2pProtocol.AUTH_TOKEN_SIZE) { (it + 1).toByte() }
        val ready = P2pProtocol.P2pReady(
            sessionId = 0x12345678,
            tcpPort = 45678,
            authToken = token,
            ssid = "DIRECT-XY-WIN",
            passphrase = "PassWord99",
            goIps = listOf("192.168.137.1"),
            lanIps = listOf("192.168.1.55"),
        )
        val readyBytes = P2pProtocol.encodeReady(ready)
        // 可封装进既有 BLE 8 字节帧头协议
        val frames = FrameCodec.encodeMessage(readyBytes, 9, 512, P2pProtocol.MSG_TYPE_P2P_READY)
        assertEquals(1, frames.size)

        val decodedReady = P2pProtocol.decodeReady(readyBytes)
        assertNotNull(decodedReady)
        assertEquals(ready.sessionId, decodedReady!!.sessionId)
        assertEquals(ready.tcpPort, decodedReady.tcpPort)
        assertArrayEquals(token, decodedReady.authToken)
        assertEquals(ready.ssid, decodedReady.ssid)
        assertEquals(ready.passphrase, decodedReady.passphrase)
        assertEquals(listOf("192.168.137.1"), decodedReady.goIps)
        assertEquals(listOf("192.168.1.55"), decodedReady.lanIps)
    }

    @Test
    fun autoChannelSelectionRoutesSmallTextToBleAndOthersToP2p() {
        assertEquals(
            ContentFormatValidator.TransferChannel.BLE,
            ContentFormatValidator.selectChannel(P2pProtocol.ContentKind.TEXT, 100),
        )
        assertEquals(
            ContentFormatValidator.TransferChannel.BLE,
            ContentFormatValidator.selectChannel(P2pProtocol.ContentKind.TEXT, FrameCodec.MAX_MESSAGE_BYTES),
        )
        assertEquals(
            ContentFormatValidator.TransferChannel.P2P,
            ContentFormatValidator.selectChannel(P2pProtocol.ContentKind.TEXT, FrameCodec.MAX_MESSAGE_BYTES + 1),
        )
        assertEquals(
            ContentFormatValidator.TransferChannel.P2P,
            ContentFormatValidator.selectChannel(P2pProtocol.ContentKind.IMAGE, 256),
        )
        assertEquals(
            ContentFormatValidator.TransferChannel.P2P,
            ContentFormatValidator.selectChannel(P2pProtocol.ContentKind.FILE, 256),
        )
    }

    @Test
    fun formatValidationChecksPngPdfDocxDocAndSanitizesNames() {
        val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        val pngRes = ContentFormatValidator.validate(P2pProtocol.ContentKind.IMAGE, "image/png", "clip.png", validPng)
        assertTrue(pngRes.valid)
        assertEquals(P2pProtocol.ContentKind.IMAGE, pngRes.resolvedKind)
        assertEquals("image/png", pngRes.resolvedMime)

        val fakePng = "not a png".toByteArray()
        assertFalse(
            ContentFormatValidator.validate(P2pProtocol.ContentKind.IMAGE, "image/png", "fake.png", fakePng).valid,
        )

        val validPdf = "%PDF-1.7\n...".toByteArray()
        val pdfRes = ContentFormatValidator.validate(
            P2pProtocol.ContentKind.FILE,
            "application/pdf",
            "../../contract.pdf",
            validPdf,
        )
        assertTrue(pdfRes.valid)
        assertEquals(P2pProtocol.ContentKind.FILE, pdfRes.resolvedKind)
        assertEquals("contract.pdf", pdfRes.sanitizedFileName)

        assertFalse(
            ContentFormatValidator.validate(
                P2pProtocol.ContentKind.FILE,
                "application/pdf",
                "broken.pdf",
                fakePng,
            ).valid,
        )

        val validDocx = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        assertTrue(
            ContentFormatValidator.validate(P2pProtocol.ContentKind.FILE, "", "doc.docx", validDocx).valid,
        )

        val validDoc = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
        )
        assertTrue(
            ContentFormatValidator.validate(P2pProtocol.ContentKind.FILE, "", "old.doc", validDoc).valid,
        )
    }
}
