package com.seamless.interconnection

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * M10 P2P 控制信令（复用既有 BLE 8 字节帧头）与 P2P TCP 二进制传输协议编解码器。
 * 与 Windows 端 p2p_protocol.h/.cpp 严格字节对齐（大端序）。
 */
object P2pProtocol {
    // BLE 控制信令 msgType
    const val MSG_TYPE_P2P_REQUEST: Byte = 0x10
    const val MSG_TYPE_P2P_READY: Byte = 0x11
    const val MSG_TYPE_P2P_REJECT: Byte = 0x12
    const val MSG_TYPE_P2P_CLOSE: Byte = 0x13

    // P2P TCP 握手与包常量
    val HANDSHAKE_MAGIC = byteArrayOf('S'.code.toByte(), 'M'.code.toByte(), 'P'.code.toByte(), 'T'.code.toByte())
    val HANDSHAKE_ACK_MAGIC = byteArrayOf('S'.code.toByte(), 'M'.code.toByte(), 'P'.code.toByte(), 'A'.code.toByte())
    const val PROTOCOL_VERSION: Int = 0x0001
    const val AUTH_TOKEN_SIZE: Int = 16
    const val SHA256_SIZE: Int = 32
    const val HANDSHAKE_SIZE: Int = 28
    const val HANDSHAKE_ACK_SIZE: Int = 8
    const val MAX_PAYLOAD_BYTES: Long = 100L * 1024L * 1024L // 100 MB

    const val PACKET_DATA_TRANSFER: Byte = 0x01
    const val PACKET_DATA_ACK: Byte = 0x02
    const val PACKET_PING: Byte = 0x03
    const val PACKET_PONG: Byte = 0x04

    enum class ContentKind(val code: Byte) {
        TEXT(0x01),
        IMAGE(0x02),
        FILE(0x03),
        ;

        companion object {
            fun fromCode(code: Byte): ContentKind = entries.firstOrNull { it.code == code } ?: FILE
        }
    }

    enum class AckCode(val code: Byte) {
        SUCCESS(0x00),
        CHECKSUM_MISMATCH(0x01),
        FORMAT_INVALID(0x02),
        WRITE_FAILED(0x03),
        SIZE_EXCEEDED(0x04),
        ;

        companion object {
            fun fromCode(code: Byte): AckCode = entries.firstOrNull { it.code == code } ?: WRITE_FAILED
        }
    }

    data class P2pRequest(
        val requestId: Int,
        val flags: Byte = 0x01,
    )

    data class P2pReady(
        val sessionId: Int,
        val tcpPort: Int,
        val authToken: ByteArray,
        val ssid: String,
        val passphrase: String,
        val goIps: List<String>,
        val lanIps: List<String>,
    )

    data class P2pReject(
        val sessionId: Int,
        val errorCode: Int,
        val reason: String,
    )

    data class P2pClose(
        val sessionId: Int,
        val reasonCode: Int = 0,
    )

    data class TransferHeader(
        val transferId: Int,
        val contentKind: ContentKind,
        val mimeType: String,
        val fileName: String,
        val payloadSize: Long,
        val sha256: ByteArray,
    )

    data class TransferAck(
        val transferId: Int,
        val code: AckCode,
        val detail: String = "",
    )

    fun encodeRequest(req: P2pRequest): ByteArray {
        val buf = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(req.requestId)
        buf.put(req.flags)
        return buf.array()
    }

    fun decodeRequest(payload: ByteArray): P2pRequest? {
        if (payload.size < 5) return null
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val reqId = buf.int
        val flags = buf.get()
        return P2pRequest(reqId, flags)
    }

    fun encodeReady(msg: P2pReady): ByteArray {
        require(msg.authToken.size == AUTH_TOKEN_SIZE)
        val ssidBytes = msg.ssid.toByteArray(Charsets.UTF_8).take(64).toByteArray()
        val passBytes = msg.passphrase.toByteArray(Charsets.UTF_8).take(64).toByteArray()
        val goRaw = msg.goIps.mapNotNull { parseIpv4(it) }.take(8)
        val lanRaw = msg.lanIps.mapNotNull { parseIpv4(it) }.take(8)

        val out = ByteArrayOutputStream()
        writeBe32(out, msg.sessionId)
        writeBe16(out, msg.tcpPort)
        out.write(msg.authToken)
        out.write(ssidBytes.size)
        out.write(ssidBytes)
        out.write(passBytes.size)
        out.write(passBytes)
        out.write(goRaw.size)
        for (ip in goRaw) out.write(ip)
        out.write(lanRaw.size)
        for (ip in lanRaw) out.write(ip)
        return out.toByteArray()
    }

    fun decodeReady(payload: ByteArray): P2pReady? {
        if (payload.size < 4 + 2 + AUTH_TOKEN_SIZE + 4) return null
        var pos = 0
        val sessionId = readBe32(payload, pos)
        pos += 4
        val tcpPort = readBe16(payload, pos)
        pos += 2
        if (tcpPort <= 0) return null
        val token = payload.copyOfRange(pos, pos + AUTH_TOKEN_SIZE)
        pos += AUTH_TOKEN_SIZE

        if (pos >= payload.size) return null
        val ssidLen = payload[pos++].toInt() and 0xFF
        if (pos + ssidLen > payload.size) return null
        val ssid = String(payload, pos, ssidLen, Charsets.UTF_8)
        pos += ssidLen

        if (pos >= payload.size) return null
        val passLen = payload[pos++].toInt() and 0xFF
        if (pos + passLen > payload.size) return null
        val passphrase = String(payload, pos, passLen, Charsets.UTF_8)
        pos += passLen

        if (pos >= payload.size) return null
        val goCount = payload[pos++].toInt() and 0xFF
        if (pos + goCount * 4 > payload.size) return null
        val goIps = ArrayList<String>(goCount)
        repeat(goCount) {
            goIps.add(formatIpv4(payload, pos))
            pos += 4
        }

        if (pos >= payload.size) return null
        val lanCount = payload[pos++].toInt() and 0xFF
        if (pos + lanCount * 4 > payload.size) return null
        val lanIps = ArrayList<String>(lanCount)
        repeat(lanCount) {
            lanIps.add(formatIpv4(payload, pos))
            pos += 4
        }

        return P2pReady(
            sessionId = sessionId,
            tcpPort = tcpPort,
            authToken = token,
            ssid = ssid,
            passphrase = passphrase,
            goIps = goIps,
            lanIps = lanIps,
        )
    }

    fun decodeReject(payload: ByteArray): P2pReject? {
        if (payload.size < 6) return null
        val sessionId = readBe32(payload, 0)
        val errCode = payload[4].toInt() and 0xFF
        val reasonLen = payload[5].toInt() and 0xFF
        if (6 + reasonLen > payload.size) return null
        val reason = String(payload, 6, reasonLen, Charsets.UTF_8)
        return P2pReject(sessionId, errCode, reason)
    }

    fun encodeClose(msg: P2pClose): ByteArray {
        val buf = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(msg.sessionId)
        buf.put(msg.reasonCode.toByte())
        return buf.array()
    }

    fun encodeHandshake(sessionId: Int, authToken: ByteArray): ByteArray {
        require(authToken.size == AUTH_TOKEN_SIZE)
        val buf = ByteBuffer.allocate(HANDSHAKE_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(HANDSHAKE_MAGIC)
        buf.putShort(PROTOCOL_VERSION.toShort())
        buf.putShort(0)
        buf.putInt(sessionId)
        buf.put(authToken)
        return buf.array()
    }

    fun decodeHandshakeAck(bytes: ByteArray): Int? {
        if (bytes.size < HANDSHAKE_ACK_SIZE) return null
        for (i in 0 until 4) {
            if (bytes[i] != HANDSHAKE_ACK_MAGIC[i]) return null
        }
        return readBe16(bytes, 4)
    }

    fun encodeTransferHeader(hdr: TransferHeader): ByteArray {
        require(hdr.sha256.size == SHA256_SIZE)
        val mimeBytes = hdr.mimeType.toByteArray(Charsets.UTF_8).take(255).toByteArray()
        val nameBytes = hdr.fileName.toByteArray(Charsets.UTF_8).take(512).toByteArray()
        val out = ByteArrayOutputStream(1 + 4 + 1 + 2 + mimeBytes.size + 2 + nameBytes.size + 8 + SHA256_SIZE)
        out.write(PACKET_DATA_TRANSFER.toInt())
        writeBe32(out, hdr.transferId)
        out.write(hdr.contentKind.code.toInt())
        writeBe16(out, mimeBytes.size)
        out.write(mimeBytes)
        writeBe16(out, nameBytes.size)
        out.write(nameBytes)
        writeBe64(out, hdr.payloadSize)
        out.write(hdr.sha256)
        return out.toByteArray()
    }

    fun encodeTransferAck(ack: TransferAck): ByteArray {
        val detailBytes = ack.detail.toByteArray(Charsets.UTF_8).take(512).toByteArray()
        val out = ByteArrayOutputStream(1 + 4 + 1 + 2 + detailBytes.size)
        out.write(PACKET_DATA_ACK.toInt())
        writeBe32(out, ack.transferId)
        out.write(ack.code.code.toInt())
        writeBe16(out, detailBytes.size)
        out.write(detailBytes)
        return out.toByteArray()
    }

    private fun writeBe16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeBe32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeBe64(out: ByteArrayOutputStream, v: Long) {
        for (shift in 56 downTo 0 step 8) {
            out.write(((v ushr shift) and 0xFF).toInt())
        }
    }

    fun readBe16(src: ByteArray, offset: Int): Int =
        ((src[offset].toInt() and 0xFF) shl 8) or (src[offset + 1].toInt() and 0xFF)

    fun readBe32(src: ByteArray, offset: Int): Int =
        ((src[offset].toInt() and 0xFF) shl 24) or
            ((src[offset + 1].toInt() and 0xFF) shl 16) or
            ((src[offset + 2].toInt() and 0xFF) shl 8) or
            (src[offset + 3].toInt() and 0xFF)

    fun readBe64(src: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (src[offset + i].toLong() and 0xFFL)
        }
        return v
    }

    private fun formatIpv4(src: ByteArray, offset: Int): String =
        "${src[offset].toInt() and 0xFF}.${src[offset + 1].toInt() and 0xFF}." +
            "${src[offset + 2].toInt() and 0xFF}.${src[offset + 3].toInt() and 0xFF}"

    private fun parseIpv4(ip: String): ByteArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val n = parts[i].toIntOrNull() ?: return null
            if (n !in 0..255) return null
            out[i] = n.toByte()
        }
        return out
    }
}
