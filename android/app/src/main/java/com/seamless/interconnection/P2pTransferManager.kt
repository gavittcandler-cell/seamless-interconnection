package com.seamless.interconnection

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

interface P2pTransferListener {
    fun onP2pLog(message: String)
    fun onSendBleControl(msgType: Byte, payload: ByteArray): Boolean
    fun onP2pContentReceived(
        kind: P2pProtocol.ContentKind,
        mimeType: String,
        fileName: String,
        bytes: ByteArray,
    ): P2pProtocol.TransferAck
    fun onP2pSendFinished(
        kind: P2pProtocol.ContentKind,
        fileName: String,
        byteLength: Int,
        success: Boolean,
        detail: String,
    )
}

/**
 * M10 Android 端 P2P 高速直连管理器：
 * - 复用既有 BLE 双向通道完成 P2P_REQUEST (0x10) / P2P_READY (0x11) 控制信令交换；
 * - 优先尝试同局域网 700ms 快速 TCP 直连（零 Wi-Fi 扰动）；
 * - 非局域网/隔离网络下自动通过 Wi-Fi Direct (WifiP2pConfig.Builder setNetworkName/setPassphrase) 无感加入电脑热点并建连；
 * - 双向 TCP 传输全链路 SHA-256 完整性校验 + 魔数格式校验。
 */
class P2pTransferManager(
    private val context: Context,
    private val listener: P2pTransferListener,
) {
    private data class OutgoingItem(
        val transferId: Int,
        val payload: ClipboardPayload,
        val sha256: ByteArray,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()
    private val writeLock = Any()
    private val stateLock = Any()

    private val isConnecting = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)
    private val requestSeq = AtomicInteger(1)
    private val transferSeq = AtomicInteger(1)

    @Volatile
    private var activeSessionId: Int = 0
    @Volatile
    private var activeSocket: Socket? = null
    @Volatile
    private var activeOut: BufferedOutputStream? = null
    @Volatile
    private var joinedWfdGroup: Boolean = false

    private val pendingOutgoing = ArrayDeque<OutgoingItem>()
    private var inFlightOutgoing: OutgoingItem? = null

    private val wifiP2pManager: WifiP2pManager? by lazy {
        context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    }
    private var p2pChannel: WifiP2pManager.Channel? = null

    fun isP2pConnected(): Boolean = isConnected.get() && activeSocket?.isClosed == false

    /**
     * 发送大文本、图片或二进制文件：
     * - 若 P2P 通道已就绪，立即流式发出；
     * - 否则自动通过 BLE 下发 P2P_REQUEST 唤醒电脑启动 P2P 并回发 P2P_READY。
     */
    fun sendContent(payload: ClipboardPayload): Boolean {
        val validation = ContentFormatValidator.validate(
            payload.kind,
            payload.mimeType,
            payload.fileName,
            payload.bytes,
        )
        if (!validation.valid) {
            notifySendFinished(payload.kind, payload.fileName, payload.bytes.size, false, validation.errorMessage)
            return false
        }

        val normalized = payload.copy(
            kind = validation.resolvedKind,
            mimeType = validation.resolvedMime,
            fileName = validation.sanitizedFileName,
        )
        val sha256 = ContentFormatValidator.computeSha256(normalized.bytes)
        val item = OutgoingItem(
            transferId = transferSeq.getAndIncrement(),
            payload = normalized,
            sha256 = sha256,
        )

        var needRequestBle = false
        synchronized(stateLock) {
            pendingOutgoing.addLast(item)
            if (!isP2pConnected() && !isConnecting.get()) {
                needRequestBle = true
            }
        }

        if (isP2pConnected()) {
            executor.execute { trySendNextOutgoing() }
            return true
        }

        if (needRequestBle) {
            val reqId = requestSeq.getAndIncrement()
            log("[P2P] 通道未就绪，已通过 BLE 发送 P2P_REQUEST (reqId=$reqId) 请求建立高速直连...")
            val reqBytes = P2pProtocol.encodeRequest(P2pProtocol.P2pRequest(reqId, flags = 0x01))
            val sent = listener.onSendBleControl(P2pProtocol.MSG_TYPE_P2P_REQUEST, reqBytes)
            if (!sent) {
                failAllPending("蓝牙通道未就绪，无法发起 P2P 建连")
                return false
            }
        }
        return true
    }

    /**
     * 收到电脑通过 BLE Notify 发来的 P2P 控制信令（0x11 READY / 0x12 REJECT / 0x13 CLOSE）。
     */
    fun handleBleControlMessage(msgType: Byte, payload: ByteArray) {
        when (msgType) {
            P2pProtocol.MSG_TYPE_P2P_READY -> {
                val ready = P2pProtocol.decodeReady(payload)
                if (ready == null) {
                    log("[P2P] 解码 P2P_READY 失败 (len=${payload.size})")
                    return
                }
                if (isP2pConnected() && activeSessionId == ready.sessionId) {
                    log("[P2P] 已有相同 sessionId=${ready.sessionId} 的直连会话，直接复用")
                    executor.execute { trySendNextOutgoing() }
                    return
                }
                if (!isConnecting.compareAndSet(false, true)) {
                    log("[P2P] 已有 P2P 建连流程在途，忽略重复 P2P_READY")
                    return
                }
                executor.execute { connectToWindowsP2p(ready) }
            }
            P2pProtocol.MSG_TYPE_P2P_REJECT -> {
                val rej = P2pProtocol.decodeReject(payload)
                val reason = rej?.reason?.ifBlank { "电脑端拒绝 P2P 建连" } ?: "电脑端拒绝 P2P 建连"
                log("[P2P] 收到电脑端 P2P_REJECT: $reason")
                failAllPending(reason)
            }
            P2pProtocol.MSG_TYPE_P2P_CLOSE -> {
                log("[P2P] 收到电脑端 P2P_CLOSE，主动释放本地直连")
                closeConnection(notifyPeer = false)
            }
        }
    }

    fun onBleDisconnected() {
        if (!isP2pConnected()) {
            failAllPending("蓝牙控制链路断开，P2P 建连已取消")
        }
    }

    fun closeConnection(notifyPeer: Boolean = true) {
        val sid = activeSessionId
        isConnected.set(false)
        isConnecting.set(false)
        activeSessionId = 0

        val sock = activeSocket
        activeSocket = null
        activeOut = null
        if (sock != null) {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }

        if (joinedWfdGroup) {
            joinedWfdGroup = false
            leaveWifiDirectGroup()
        }

        if (notifyPeer && sid != 0) {
            listener.onSendBleControl(
                P2pProtocol.MSG_TYPE_P2P_CLOSE,
                P2pProtocol.encodeClose(P2pProtocol.P2pClose(sid, 0)),
            )
        }
        failAllPending("P2P 连接已断开")
    }

    private fun connectToWindowsP2p(ready: P2pProtocol.P2pReady) {
        try {
            log(
                "[P2P] 收到电脑 P2P_READY (session=${ready.sessionId}, port=${ready.tcpPort}, " +
                    "lanIps=${ready.lanIps}, goIps=${ready.goIps}, ssid=${ready.ssid.ifEmpty { "-" }})",
            )

            // 1. 优先尝试局域网同网段快速直连（零 Wi-Fi Direct 切换开销）
            var sock: Socket? = null
            for (lanIp in ready.lanIps) {
                sock = tryTcpHandshake(lanIp, ready.tcpPort, ready.sessionId, ready.authToken, LAN_CONNECT_TIMEOUT_MS)
                if (sock != null) {
                    log("[P2P] 已通过同局域网高速通道直连电脑: $lanIp:${ready.tcpPort}")
                    break
                }
            }

            // 2. 局域网不可达时，无感切入 Wi-Fi Direct 直连电脑虚拟热点
            if (sock == null && ready.ssid.isNotBlank() && ready.passphrase.isNotBlank()) {
                log("[P2P] 局域网不可达，自动切换 Wi-Fi Direct 无感建连 (${ready.ssid})...")
                val goIpFromP2p = joinWifiDirectLegacyAp(ready.ssid, ready.passphrase)
                val candidates = LinkedHashSet<String>()
                if (!goIpFromP2p.isNullOrBlank()) candidates.add(goIpFromP2p)
                candidates.addAll(ready.goIps)
                if (candidates.isEmpty()) candidates.add("192.168.137.1")

                for (ip in candidates) {
                    sock = tryTcpHandshake(ip, ready.tcpPort, ready.sessionId, ready.authToken, WFD_CONNECT_TIMEOUT_MS)
                    if (sock != null) {
                        log("[P2P] 已通过 Wi-Fi Direct 直连电脑: $ip:${ready.tcpPort}")
                        break
                    }
                }
            }

            if (sock == null) {
                log("[P2P] 所有候选地址均无法建立直连，放弃本次 P2P 建连")
                failAllPending("无法建立 P2P 直连，请确认双端 Wi-Fi 已开启")
                return
            }

            activeSocket = sock
            activeOut = BufferedOutputStream(sock.getOutputStream(), STREAM_BUFFER_BYTES)
            activeSessionId = ready.sessionId
            isConnected.set(true)
            isConnecting.set(false)

            executor.execute { readerLoop(sock) }
            trySendNextOutgoing()
        } finally {
            isConnecting.set(false)
        }
    }

    private fun tryTcpHandshake(
        host: String,
        port: Int,
        sessionId: Int,
        authToken: ByteArray,
        connectTimeoutMs: Int,
    ): Socket? {
        val sock = Socket()
        return try {
            sock.tcpNoDelay = true
            sock.sendBufferSize = STREAM_BUFFER_BYTES
            sock.receiveBufferSize = STREAM_BUFFER_BYTES
            sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
            sock.soTimeout = HANDSHAKE_IO_TIMEOUT_MS

            val out = sock.getOutputStream()
            out.write(P2pProtocol.encodeHandshake(sessionId, authToken))
            out.flush()

            val ackBuf = ByteArray(P2pProtocol.HANDSHAKE_ACK_SIZE)
            DataInputStream(sock.getInputStream()).readFully(ackBuf)
            val status = P2pProtocol.decodeHandshakeAck(ackBuf)
            if (status != 0) {
                sock.close()
                null
            } else {
                sock.soTimeout = SOCKET_READ_TIMEOUT_MS
                sock
            }
        } catch (_: Exception) {
            try {
                sock.close()
            } catch (_: Exception) {
            }
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun joinWifiDirectLegacyAp(ssid: String, passphrase: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            log("[P2P] 当前系统低于 Android 10，跳过 WifiP2pConfig 免确认直连")
            return null
        }
        if (!hasWifiDirectPermission()) {
            log("[P2P] 缺少 NEARBY_WIFI_DEVICES / 定位权限，无法调用 Wi-Fi Direct")
            return null
        }
        val mgr = wifiP2pManager ?: return null
        val ch = p2pChannel ?: mgr.initialize(context.applicationContext, Looper.getMainLooper(), null).also {
            p2pChannel = it
        } ?: return null

        val config = try {
            WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .build()
        } catch (e: Exception) {
            log("[P2P] 构造 WifiP2pConfig 异常: ${e.message}")
            return null
        }

        val connectLatch = CountDownLatch(1)
        val connectOk = AtomicBoolean(false)
        mgr.connect(
            ch,
            config,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    connectOk.set(true)
                    connectLatch.countDown()
                }

                override fun onFailure(reason: Int) {
                    log("[P2P] WifiP2pManager.connect 失败 (reason=$reason)")
                    connectLatch.countDown()
                }
            },
        )
        connectLatch.await(4, TimeUnit.SECONDS)
        if (!connectOk.get()) {
            return null
        }

        // 轮询等待 groupFormed 并解析组主 IP（上限 10 秒）
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val infoLatch = CountDownLatch(1)
            val resolvedIp = AtomicReference<String?>(null)
            mgr.requestConnectionInfo(ch) { info ->
                if (info != null && info.groupFormed) {
                    resolvedIp.set(info.groupOwnerAddress?.hostAddress)
                }
                infoLatch.countDown()
            }
            infoLatch.await(1, TimeUnit.SECONDS)
            val ip = resolvedIp.get()
            if (!ip.isNullOrBlank()) {
                joinedWfdGroup = true
                return ip
            }
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
                break
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun leaveWifiDirectGroup() {
        val mgr = wifiP2pManager ?: return
        val ch = p2pChannel ?: return
        try {
            mgr.removeGroup(ch, null)
        } catch (_: Exception) {
        }
    }

    private fun hasWifiDirectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.NEARBY_WIFI_DEVICES,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun trySendNextOutgoing() {
        val item: OutgoingItem
        val out: BufferedOutputStream
        synchronized(stateLock) {
            if (!isP2pConnected() || inFlightOutgoing != null || pendingOutgoing.isEmpty()) return
            out = activeOut ?: return
            item = pendingOutgoing.removeFirst()
            inFlightOutgoing = item
        }

        val hdr = P2pProtocol.TransferHeader(
            transferId = item.transferId,
            contentKind = item.payload.kind,
            mimeType = item.payload.mimeType,
            fileName = item.payload.fileName,
            payloadSize = item.payload.bytes.size.toLong(),
            sha256 = item.sha256,
        )
        val hdrBytes = P2pProtocol.encodeTransferHeader(hdr)
        val ok = try {
            synchronized(writeLock) {
                out.write(hdrBytes)
                out.write(item.payload.bytes)
                out.flush()
            }
            true
        } catch (e: Exception) {
            log("[P2P] 发送数据异常: ${e.message}")
            false
        }

        if (!ok) {
            synchronized(stateLock) {
                if (inFlightOutgoing?.transferId == item.transferId) {
                    inFlightOutgoing = null
                }
            }
            notifySendFinished(
                item.payload.kind,
                item.payload.fileName,
                item.payload.bytes.size,
                false,
                "P2P 发送中途连接中断",
            )
            closeConnection(notifyPeer = false)
        } else {
            log(
                "[P2P][手机 -> 电脑] 已发送 id=${item.transferId} file=${item.payload.fileName} " +
                    "(${item.payload.bytes.size} B)",
            )
        }
    }

    private fun readerLoop(sock: Socket) {
        try {
            val dis = DataInputStream(BufferedInputStream(sock.getInputStream(), STREAM_BUFFER_BYTES))
            while (isConnected.get() && !sock.isClosed) {
                val pktType = try {
                    dis.readByte()
                } catch (_: Exception) {
                    break
                }

                when (pktType) {
                    P2pProtocol.PACKET_PING -> {
                        val out = activeOut ?: break
                        synchronized(writeLock) {
                            out.write(P2pProtocol.PACKET_PONG.toInt())
                            out.flush()
                        }
                    }
                    P2pProtocol.PACKET_PONG -> Unit
                    P2pProtocol.PACKET_DATA_ACK -> {
                        val fixed = ByteArray(7)
                        dis.readFully(fixed)
                        val transferId = P2pProtocol.readBe32(fixed, 0)
                        val code = P2pProtocol.AckCode.fromCode(fixed[4])
                        val detailLen = P2pProtocol.readBe16(fixed, 5)
                        val detail = if (detailLen in 1..1024) {
                            val buf = ByteArray(detailLen)
                            dis.readFully(buf)
                            String(buf, Charsets.UTF_8)
                        } else {
                            ""
                        }

                        var finished: OutgoingItem? = null
                        synchronized(stateLock) {
                            if (inFlightOutgoing?.transferId == transferId) {
                                finished = inFlightOutgoing
                                inFlightOutgoing = null
                            }
                        }
                        finished?.let { item ->
                            val ok = code == P2pProtocol.AckCode.SUCCESS
                            val msg = detail.ifBlank {
                                if (ok) "已通过 P2P 送达电脑" else "电脑端校验或写入失败 ($code)"
                            }
                            notifySendFinished(
                                item.payload.kind,
                                item.payload.fileName,
                                item.payload.bytes.size,
                                ok,
                                msg,
                            )
                        }
                        executor.execute { trySendNextOutgoing() }
                    }
                    P2pProtocol.PACKET_DATA_TRANSFER -> {
                        val head1 = ByteArray(7)
                        dis.readFully(head1)
                        val transferId = P2pProtocol.readBe32(head1, 0)
                        val kind = P2pProtocol.ContentKind.fromCode(head1[4])
                        val mimeLen = P2pProtocol.readBe16(head1, 5)
                        if (mimeLen > 512) break
                        val mimeType = if (mimeLen > 0) {
                            val b = ByteArray(mimeLen)
                            dis.readFully(b)
                            String(b, Charsets.UTF_8)
                        } else ""

                        val nameLenBuf = ByteArray(2)
                        dis.readFully(nameLenBuf)
                        val nameLen = P2pProtocol.readBe16(nameLenBuf, 0)
                        if (nameLen > 1024) break
                        val fileName = if (nameLen > 0) {
                            val b = ByteArray(nameLen)
                            dis.readFully(b)
                            String(b, Charsets.UTF_8)
                        } else ""

                        val sizeAndHash = ByteArray(8 + P2pProtocol.SHA256_SIZE)
                        dis.readFully(sizeAndHash)
                        val payloadSize = P2pProtocol.readBe64(sizeAndHash, 0)
                        val declaredHash = sizeAndHash.copyOfRange(8, 8 + P2pProtocol.SHA256_SIZE)

                        if (payloadSize <= 0 || payloadSize > P2pProtocol.MAX_PAYLOAD_BYTES) {
                            sendAck(P2pProtocol.TransferAck(transferId, P2pProtocol.AckCode.SIZE_EXCEEDED, "超过 100 MB 上限"))
                            break
                        }

                        val payload = ByteArray(payloadSize.toInt())
                        dis.readFully(payload)

                        val actualHash = ContentFormatValidator.computeSha256(payload)
                        val ack = if (!MessageDigest.isEqual(actualHash, declaredHash)) {
                            log("[P2P] SHA-256 完整性校验失败: $fileName")
                            P2pProtocol.TransferAck(transferId, P2pProtocol.AckCode.CHECKSUM_MISMATCH, "SHA-256 校验失败")
                        } else {
                            val validation = ContentFormatValidator.validate(kind, mimeType, fileName, payload)
                            if (!validation.valid) {
                                log("[P2P] 内容格式校验失败: ${validation.errorMessage}")
                                P2pProtocol.TransferAck(
                                    transferId,
                                    P2pProtocol.AckCode.FORMAT_INVALID,
                                    validation.errorMessage,
                                )
                            } else {
                                listener.onP2pContentReceived(
                                    validation.resolvedKind,
                                    validation.resolvedMime,
                                    validation.sanitizedFileName,
                                    payload,
                                ).copy(transferId = transferId)
                            }
                        }
                        sendAck(ack)
                    }
                    else -> break
                }
            }
        } catch (e: Exception) {
            log("[P2P] 读取循环结束: ${e.message}")
        } finally {
            if (activeSocket === sock) {
                closeConnection(notifyPeer = false)
            }
        }
    }

    private fun sendAck(ack: P2pProtocol.TransferAck) {
        val out = activeOut ?: return
        val bytes = P2pProtocol.encodeTransferAck(ack)
        try {
            synchronized(writeLock) {
                out.write(bytes)
                out.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun failAllPending(reason: String) {
        val failed = ArrayList<OutgoingItem>()
        synchronized(stateLock) {
            inFlightOutgoing?.let { failed.add(it) }
            inFlightOutgoing = null
            while (pendingOutgoing.isNotEmpty()) {
                failed.add(pendingOutgoing.removeFirst())
            }
        }
        for (item in failed) {
            notifySendFinished(item.payload.kind, item.payload.fileName, item.payload.bytes.size, false, reason)
        }
    }

    private fun notifySendFinished(
        kind: P2pProtocol.ContentKind,
        fileName: String,
        byteLength: Int,
        success: Boolean,
        detail: String,
    ) {
        mainHandler.post {
            listener.onP2pSendFinished(kind, fileName, byteLength, success, detail)
        }
    }

    private fun log(message: String) {
        mainHandler.post { listener.onP2pLog(message) }
    }

    companion object {
        private const val LAN_CONNECT_TIMEOUT_MS = 700
        private const val WFD_CONNECT_TIMEOUT_MS = 3500
        private const val HANDSHAKE_IO_TIMEOUT_MS = 5000
        private const val SOCKET_READ_TIMEOUT_MS = 90_000
        private const val STREAM_BUFFER_BYTES = 256 * 1024
    }
}
