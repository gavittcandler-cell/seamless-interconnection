#include "p2p_server.h"
#include "content_validator.h"
#include "utf8_util.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#include <windows.h>

#include <winrt/Windows.Devices.WiFiDirect.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Security.Credentials.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <mutex>
#include <sstream>
#include <thread>

namespace seamless {

namespace {

using namespace winrt;
using namespace winrt::Windows::Devices::WiFiDirect;

constexpr int kIdleTimeoutSeconds = 90;
constexpr int kPeerConnectTimeoutMs = 20000;
constexpr int kSocketIoTimeoutMs = 30000;
constexpr size_t kStreamChunkBytes = 64 * 1024;

uint16_t ReadBe16(const uint8_t* p) {
    return static_cast<uint16_t>((static_cast<uint16_t>(p[0]) << 8) | p[1]);
}

uint32_t ReadBe32(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) |
           static_cast<uint32_t>(p[3]);
}

uint64_t ReadBe64(const uint8_t* p) {
    uint64_t v = 0;
    for (int i = 0; i < 8; ++i) {
        v = (v << 8) | p[i];
    }
    return v;
}

bool ConstantTimeEqual(const uint8_t* a, const uint8_t* b, size_t n) {
    uint8_t diff = 0;
    for (size_t i = 0; i < n; ++i) {
        diff |= static_cast<uint8_t>(a[i] ^ b[i]);
    }
    return diff == 0;
}

bool SendAll(SOCKET sock, const uint8_t* data, size_t len) {
    size_t sentTotal = 0;
    while (sentTotal < len) {
        const int chunk = static_cast<int>(std::min<size_t>(len - sentTotal, kStreamChunkBytes));
        const int n = send(sock, reinterpret_cast<const char*>(data + sentTotal), chunk, 0);
        if (n <= 0) {
            return false;
        }
        sentTotal += static_cast<size_t>(n);
    }
    return true;
}

bool RecvAll(SOCKET sock, uint8_t* dst, size_t len) {
    size_t got = 0;
    while (got < len) {
        const int chunk = static_cast<int>(std::min<size_t>(len - got, kStreamChunkBytes));
        const int n = recv(sock, reinterpret_cast<char*>(dst + got), chunk, 0);
        if (n <= 0) {
            return false;
        }
        got += static_cast<size_t>(n);
    }
    return true;
}

void EnumerateLocalIpv4(
    std::vector<std::array<uint8_t, 4>>& outGoIps,
    std::vector<std::array<uint8_t, 4>>& outLanIps) {
    outGoIps.clear();
    outLanIps.clear();

    ULONG bufLen = 16 * 1024;
    std::vector<uint8_t> buf(bufLen);
    ULONG ret = GetAdaptersAddresses(
        AF_INET,
        GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER,
        nullptr,
        reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buf.data()),
        &bufLen);
    if (ret == ERROR_BUFFER_OVERFLOW) {
        buf.resize(bufLen);
        ret = GetAdaptersAddresses(
            AF_INET,
            GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER,
            nullptr,
            reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buf.data()),
            &bufLen);
    }
    if (ret != NO_ERROR) {
        return;
    }

    auto addUnique = [](std::vector<std::array<uint8_t, 4>>& list, const std::array<uint8_t, 4>& ip) {
        if (std::find(list.begin(), list.end(), ip) == list.end()) {
            list.push_back(ip);
        }
    };

    for (auto* aa = reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buf.data()); aa != nullptr; aa = aa->Next) {
        if (aa->OperStatus != IfOperStatusUp) continue;
        if (aa->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;

        const std::wstring desc = aa->Description ? std::wstring(aa->Description) : std::wstring();
        const std::wstring friendly = aa->FriendlyName ? std::wstring(aa->FriendlyName) : std::wstring();
        // 排除 Hyper-V / WSL / VMware / VirtualBox 等虚拟网卡，避免误报 172.x.x.x 为局域网或 WFD 地址
        const bool isVmOrContainerNic =
            desc.find(L"Hyper-V") != std::wstring::npos ||
            desc.find(L"VMware") != std::wstring::npos ||
            desc.find(L"VirtualBox") != std::wstring::npos ||
            friendly.find(L"WSL") != std::wstring::npos ||
            friendly.find(L"vEthernet") != std::wstring::npos;
        if (isVmOrContainerNic) {
            continue;
        }
        const bool isWfdAdapter =
            desc.find(L"Wi-Fi Direct") != std::wstring::npos ||
            friendly.find(L"Local Area Connection*") != std::wstring::npos ||
            friendly.find(L"本地连接*") != std::wstring::npos;

        for (auto* ua = aa->FirstUnicastAddress; ua != nullptr; ua = ua->Next) {
            if (!ua->Address.lpSockaddr || ua->Address.lpSockaddr->sa_family != AF_INET) {
                continue;
            }
            const auto* sin = reinterpret_cast<const sockaddr_in*>(ua->Address.lpSockaddr);
            const uint8_t* b = reinterpret_cast<const uint8_t*>(&sin->sin_addr.s_addr);
            std::array<uint8_t, 4> ip = {b[0], b[1], b[2], b[3]};
            // 忽略回环与未分配 APIPA (169.254.x.x)
            if (ip[0] == 127 || (ip[0] == 169 && ip[1] == 254) || (ip[0] == 0)) {
                continue;
            }
            if (isWfdAdapter || (ip[0] == 192 && ip[1] == 168 && (ip[2] == 137 || ip[2] == 173))) {
                addUnique(outGoIps, ip);
            } else {
                addUnique(outLanIps, ip);
            }
        }
    }
}

void ConfigureSocket(SOCKET s) {
    int nodelay = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));
    int bufSize = 256 * 1024;
    setsockopt(s, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<const char*>(&bufSize), sizeof(bufSize));
    setsockopt(s, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&bufSize), sizeof(bufSize));
    DWORD timeout = kSocketIoTimeoutMs;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeout), sizeof(timeout));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char*>(&timeout), sizeof(timeout));
}

}  // namespace

struct P2pServer::Impl {
    struct OutgoingTask {
        uint32_t transferId = 0;
        TransferContentKind kind = TransferContentKind::File;
        std::string mimeType;
        std::string fileName;
        std::vector<uint8_t> bytes;
        std::array<uint8_t, kP2pSha256Size> sha256{};
        std::chrono::steady_clock::time_point deadline{};
    };

    RollingLogger& logger;
    P2pServerCallbacks callbacks;

    bool wsaInitialized = false;
    std::atomic<bool> stopping{false};
    std::atomic<bool> serverRunning{false};
    std::atomic<bool> peerAuthenticated{false};

    std::mutex stateMutex;
    std::condition_variable stateCv;

    SOCKET listenSock = INVALID_SOCKET;
    SOCKET clientSock = INVALID_SOCKET;
    std::mutex clientSendMutex;

    uint32_t sessionId = 0;
    uint16_t listenPort = 0;
    std::array<uint8_t, kP2pAuthTokenSize> authToken{};
    std::string wfdSsid;
    std::string wfdPassphrase;
    WiFiDirectAdvertisementPublisher wfdPublisher{nullptr};
    bool wfdStarted = false;

    uint32_t nextTransferId = 1;
    std::deque<OutgoingTask> pendingQueue;
    bool awaitingAck = false;
    OutgoingTask inFlightTask{};
    std::chrono::steady_clock::time_point lastActivity{};

    std::thread acceptThread;
    std::thread clientThread;
    std::thread watchdogThread;

    Impl(RollingLogger& l, P2pServerCallbacks cb)
        : logger(l), callbacks(std::move(cb)) {
        WSADATA wsa{};
        if (WSAStartup(MAKEWORD(2, 2), &wsa) == 0) {
            wsaInitialized = true;
        }
        uint32_t rnd = 1;
        GenerateSecureRandomBytes(reinterpret_cast<uint8_t*>(&rnd), sizeof(rnd));
        nextTransferId = (rnd % 0x7FFFFFFF) + 1;
    }

    ~Impl() {
        StopAll();
        if (wsaInitialized) {
            WSACleanup();
            wsaInitialized = false;
        }
    }

    void StartWfdLegacyApLocked() {
        if (wfdStarted) {
            return;
        }
        try {
            wfdPublisher = WiFiDirectAdvertisementPublisher();
            auto adv = wfdPublisher.Advertisement();
            adv.ListenStateDiscoverability(WiFiDirectAdvertisementListenStateDiscoverability::Normal);
            adv.IsAutonomousGroupOwnerEnabled(true);
            auto legacy = adv.LegacySettings();
            legacy.IsEnabled(true);

            wfdPublisher.Start();
            // 读取系统自动生成的 DIRECT-xx SSID 与 Passphrase
            wfdSsid = WideToUtf8(std::wstring_view(legacy.Ssid()));
            auto cred = legacy.Passphrase();
            if (cred) {
                wfdPassphrase = WideToUtf8(std::wstring_view(cred.Password()));
            }
            wfdStarted = true;
            logger.Info(
                "[P2P] Wi-Fi Direct Legacy AP 已启动: SSID=" + wfdSsid +
                " (passLen=" + std::to_string(wfdPassphrase.size()) + ")");
        } catch (const winrt::hresult_error& ex) {
            logger.Warn(
                "[P2P] 启动 Wi-Fi Direct Legacy AP 失败 (将仅依赖局域网直连): 0x" +
                ([&] {
                    std::ostringstream oss;
                    oss << std::hex << static_cast<uint32_t>(ex.code().value);
                    return oss.str();
                })());
            wfdPublisher = nullptr;
            wfdSsid.clear();
            wfdPassphrase.clear();
            wfdStarted = false;
        } catch (...) {
            logger.Warn("[P2P] 启动 Wi-Fi Direct Legacy AP 发生未知异常");
            wfdPublisher = nullptr;
            wfdSsid.clear();
            wfdPassphrase.clear();
            wfdStarted = false;
        }
    }

    void StopWfdLegacyApLocked() {
        if (wfdPublisher) {
            try {
                wfdPublisher.Stop();
            } catch (...) {
            }
            wfdPublisher = nullptr;
        }
        wfdStarted = false;
        wfdSsid.clear();
        wfdPassphrase.clear();
    }

    bool EnsureServerStartedLocked(P2pReadyMessage& outReady) {
        if (!wsaInitialized) {
            return false;
        }
        if (!serverRunning.load()) {
            SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
            if (s == INVALID_SOCKET) {
                logger.Error("[P2P] 创建 TCP 监听套接字失败");
                return false;
            }
            int reuse = 1;
            setsockopt(s, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));

            sockaddr_in addr{};
            addr.sin_family = AF_INET;
            addr.sin_addr.s_addr = htonl(INADDR_ANY);
            addr.sin_port = 0;  // 动态分配空闲端口

            if (bind(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == SOCKET_ERROR ||
                listen(s, 2) == SOCKET_ERROR) {
                logger.Error("[P2P] TCP bind/listen 失败, err=" + std::to_string(WSAGetLastError()));
                closesocket(s);
                return false;
            }

            sockaddr_in bound{};
            int boundLen = sizeof(bound);
            if (getsockname(s, reinterpret_cast<sockaddr*>(&bound), &boundLen) != 0) {
                closesocket(s);
                return false;
            }

            listenSock = s;
            listenPort = ntohs(bound.sin_port);
            GenerateSecureRandomBytes(reinterpret_cast<uint8_t*>(&sessionId), sizeof(sessionId));
            if (sessionId == 0) sessionId = 1;
            GenerateSecureRandomBytes(authToken.data(), authToken.size());
            lastActivity = std::chrono::steady_clock::now();

            StartWfdLegacyApLocked();

            stopping.store(false);
            serverRunning.store(true);

            if (acceptThread.joinable()) acceptThread.join();
            acceptThread = std::thread(&Impl::AcceptLoop, this);

            if (watchdogThread.joinable()) watchdogThread.join();
            watchdogThread = std::thread(&Impl::WatchdogLoop, this);

            logger.Info(
                "[P2P] TCP 服务端已就绪: port=" + std::to_string(listenPort) +
                ", sessionId=" + std::to_string(sessionId));
        } else {
            lastActivity = std::chrono::steady_clock::now();
        }

        outReady = P2pReadyMessage{};
        outReady.sessionId = sessionId;
        outReady.tcpPort = listenPort;
        outReady.authToken = authToken;
        outReady.ssid = wfdSsid;
        outReady.passphrase = wfdPassphrase;
        EnumerateLocalIpv4(outReady.goIps, outReady.lanIps);
        if (wfdStarted && outReady.goIps.empty()) {
            // Windows Wi-Fi Direct Legacy AP 默认组主 IP 兜底
            outReady.goIps.push_back({192, 168, 137, 1});
        }
        return true;
    }

    void CloseClientSocketLocked() {
        peerAuthenticated.store(false);
        if (clientSock != INVALID_SOCKET) {
            shutdown(clientSock, SD_BOTH);
            closesocket(clientSock);
            clientSock = INVALID_SOCKET;
        }
    }

    void FailPendingTasksLocked(const std::wstring& reason) {
        std::vector<OutgoingTask> failed;
        if (awaitingAck) {
            failed.push_back(std::move(inFlightTask));
            awaitingAck = false;
        }
        while (!pendingQueue.empty()) {
            failed.push_back(std::move(pendingQueue.front()));
            pendingQueue.pop_front();
        }
        for (const auto& t : failed) {
            if (callbacks.onSendFinished) {
                callbacks.onSendFinished(P2pSendOutcome{
                    false, t.kind, t.fileName, t.bytes.size(), reason});
            }
        }
    }

    void StopAll() {
        stopping.store(true);
        stateCv.notify_all();

        SOCKET lSock = INVALID_SOCKET;
        {
            std::lock_guard<std::mutex> lock(stateMutex);
            lSock = listenSock;
            listenSock = INVALID_SOCKET;
            CloseClientSocketLocked();
            StopWfdLegacyApLocked();
            FailPendingTasksLocked(L"P2P 通道已关闭");
        }
        if (lSock != INVALID_SOCKET) {
            closesocket(lSock);
        }

        if (acceptThread.joinable() && acceptThread.get_id() != std::this_thread::get_id()) {
            acceptThread.join();
        }
        if (clientThread.joinable() && clientThread.get_id() != std::this_thread::get_id()) {
            clientThread.join();
        }
        if (watchdogThread.joinable() && watchdogThread.get_id() != std::this_thread::get_id()) {
            watchdogThread.join();
        }
        serverRunning.store(false);
    }

    void AcceptLoop() {
        winrt::init_apartment(winrt::apartment_type::multi_threaded);
        while (!stopping.load()) {
            SOCKET ls = INVALID_SOCKET;
            {
                std::lock_guard<std::mutex> lock(stateMutex);
                ls = listenSock;
            }
            if (ls == INVALID_SOCKET) break;

            sockaddr_in peerAddr{};
            int addrLen = sizeof(peerAddr);
            SOCKET incoming = accept(ls, reinterpret_cast<sockaddr*>(&peerAddr), &addrLen);
            if (incoming == INVALID_SOCKET) {
                if (stopping.load()) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
                continue;
            }

            ConfigureSocket(incoming);

            // 读取并校验 28 字节握手包
            uint8_t hsBuf[kP2pHandshakeSize]{};
            P2pHandshake hs{};
            bool authOk = false;
            if (RecvAll(incoming, hsBuf, sizeof(hsBuf)) && DecodeP2pHandshake(hsBuf, sizeof(hsBuf), hs)) {
                std::lock_guard<std::mutex> lock(stateMutex);
                if (hs.sessionId == sessionId &&
                    ConstantTimeEqual(hs.authToken.data(), authToken.data(), kP2pAuthTokenSize)) {
                    authOk = true;
                }
            }

            const auto ack = EncodeP2pHandshakeAck(authOk ? 0 : 1);
            SendAll(incoming, ack.data(), ack.size());

            if (!authOk) {
                logger.Warn("[P2P] 拒绝未通过令牌校验的 TCP 连接");
                closesocket(incoming);
                continue;
            }

            char ipStr[INET_ADDRSTRLEN]{};
            inet_ntop(AF_INET, &peerAddr.sin_addr, ipStr, sizeof(ipStr));
            logger.Info(std::string("[P2P] 手机已完成高速直连握手: ") + ipStr);

            // 若有旧客户端线程先关闭
            {
                std::lock_guard<std::mutex> lock(stateMutex);
                CloseClientSocketLocked();
            }
            if (clientThread.joinable()) {
                clientThread.join();
            }
            {
                std::lock_guard<std::mutex> lock(stateMutex);
                clientSock = incoming;
                peerAuthenticated.store(true);
                lastActivity = std::chrono::steady_clock::now();
            }
            clientThread = std::thread(&Impl::ClientLoop, this, incoming);
            TryDispatchNextOutgoing();
        }
        winrt::uninit_apartment();
    }

    void TryDispatchNextOutgoing() {
        OutgoingTask task;
        SOCKET sock = INVALID_SOCKET;
        {
            std::lock_guard<std::mutex> lock(stateMutex);
            if (!peerAuthenticated.load() || clientSock == INVALID_SOCKET || awaitingAck || pendingQueue.empty()) {
                return;
            }
            task = std::move(pendingQueue.front());
            pendingQueue.pop_front();
            inFlightTask = task;
            awaitingAck = true;
            sock = clientSock;
            lastActivity = std::chrono::steady_clock::now();
        }

        P2pTransferHeader hdr;
        hdr.transferId = task.transferId;
        hdr.contentKind = task.kind;
        hdr.mimeType = task.mimeType;
        hdr.fileName = task.fileName;
        hdr.payloadSize = task.bytes.size();
        hdr.sha256 = task.sha256;

        const auto hdrBytes = EncodeP2pTransferHeader(hdr);
        bool sentOk = false;
        {
            std::lock_guard<std::mutex> sendLock(clientSendMutex);
            sentOk = SendAll(sock, hdrBytes.data(), hdrBytes.size()) &&
                     SendAll(sock, task.bytes.data(), task.bytes.size());
        }

        if (!sentOk) {
            logger.Warn("[P2P] 发送数据包失败: " + task.fileName);
            std::lock_guard<std::mutex> lock(stateMutex);
            awaitingAck = false;
            CloseClientSocketLocked();
            if (callbacks.onSendFinished) {
                callbacks.onSendFinished(P2pSendOutcome{
                    false, task.kind, task.fileName, task.bytes.size(), L"P2P 发送中途连接断开"});
            }
        } else {
            logger.Info(
                "[P2P][电脑 -> 手机] 已发出数据包 id=" + std::to_string(task.transferId) +
                " file=" + task.fileName + " (" + std::to_string(task.bytes.size()) + " B)");
        }
    }

    void ClientLoop(SOCKET sock) {
        while (!stopping.load()) {
            uint8_t pktTypeByte = 0;
            if (!RecvAll(sock, &pktTypeByte, 1)) {
                break;
            }
            {
                std::lock_guard<std::mutex> lock(stateMutex);
                lastActivity = std::chrono::steady_clock::now();
            }

            const auto pktType = static_cast<P2pPacketType>(pktTypeByte);
            if (pktType == P2pPacketType::Ping) {
                const uint8_t pong = static_cast<uint8_t>(P2pPacketType::Pong);
                std::lock_guard<std::mutex> sendLock(clientSendMutex);
                if (!SendAll(sock, &pong, 1)) break;
                continue;
            }
            if (pktType == P2pPacketType::Pong) {
                continue;
            }
            if (pktType == P2pPacketType::DataAck) {
                uint8_t fixed[7]{};
                if (!RecvAll(sock, fixed, sizeof(fixed))) break;
                const uint32_t transferId = ReadBe32(fixed);
                const auto code = static_cast<TransferAckCode>(fixed[4]);
                const uint16_t detailLen = ReadBe16(fixed + 5);
                std::string detail;
                if (detailLen > 0) {
                    if (detailLen > 1024) break;
                    detail.resize(detailLen);
                    if (!RecvAll(sock, reinterpret_cast<uint8_t*>(detail.data()), detailLen)) break;
                }

                bool matched = false;
                OutgoingTask doneTask;
                {
                    std::lock_guard<std::mutex> lock(stateMutex);
                    if (awaitingAck && inFlightTask.transferId == transferId) {
                        doneTask = std::move(inFlightTask);
                        awaitingAck = false;
                        matched = true;
                    }
                }
                if (matched && callbacks.onSendFinished) {
                    const bool ok = (code == TransferAckCode::Success);
                    std::wstring detailW = Utf8ToWide(detail);
                    if (detailW.empty()) {
                        detailW = ok ? L"已通过 P2P 高速送达手机" : L"手机端校验或保存失败";
                    }
                    callbacks.onSendFinished(P2pSendOutcome{
                        ok, doneTask.kind, doneTask.fileName, doneTask.bytes.size(), detailW});
                }
                TryDispatchNextOutgoing();
                continue;
            }
            if (pktType == P2pPacketType::DataTransfer) {
                uint8_t head1[7]{};
                if (!RecvAll(sock, head1, sizeof(head1))) break;
                const uint32_t transferId = ReadBe32(head1);
                const auto kind = static_cast<TransferContentKind>(head1[4]);
                const uint16_t mimeLen = ReadBe16(head1 + 5);
                if (mimeLen > 512) break;
                std::string mimeType(mimeLen, '\0');
                if (mimeLen > 0 && !RecvAll(sock, reinterpret_cast<uint8_t*>(mimeType.data()), mimeLen)) break;

                uint8_t nameLenBuf[2]{};
                if (!RecvAll(sock, nameLenBuf, 2)) break;
                const uint16_t nameLen = ReadBe16(nameLenBuf);
                if (nameLen > 1024) break;
                std::string fileName(nameLen, '\0');
                if (nameLen > 0 && !RecvAll(sock, reinterpret_cast<uint8_t*>(fileName.data()), nameLen)) break;

                uint8_t sizeAndHash[8 + kP2pSha256Size]{};
                if (!RecvAll(sock, sizeAndHash, sizeof(sizeAndHash))) break;
                const uint64_t payloadSize = ReadBe64(sizeAndHash);
                std::array<uint8_t, kP2pSha256Size> declaredHash{};
                std::copy_n(sizeAndHash + 8, kP2pSha256Size, declaredHash.begin());

                if (payloadSize == 0 || payloadSize > kP2pMaxPayloadBytes) {
                    logger.Warn("[P2P] 拒绝异常大小载荷: " + std::to_string(payloadSize));
                    const auto ackBytes = EncodeP2pTransferAck(
                        P2pTransferAck{transferId, TransferAckCode::SizeExceeded, "超过 100 MB 上限"});
                    std::lock_guard<std::mutex> sendLock(clientSendMutex);
                    SendAll(sock, ackBytes.data(), ackBytes.size());
                    break;
                }

                std::vector<uint8_t> payload(static_cast<size_t>(payloadSize));
                if (!RecvAll(sock, payload.data(), payload.size())) break;

                // 1. SHA-256 完整性校验
                std::array<uint8_t, kP2pSha256Size> actualHash{};
                const bool hashOk = ComputeSha256(payload.data(), payload.size(), actualHash) &&
                                    ConstantTimeEqual(actualHash.data(), declaredHash.data(), kP2pSha256Size);
                P2pReceiveResult recvRes;
                if (!hashOk) {
                    logger.Warn("[P2P] SHA-256 完整性校验失败: " + fileName);
                    recvRes = {TransferAckCode::ChecksumMismatch, "SHA-256 校验失败"};
                } else {
                    // 2. 格式魔数校验
                    const auto val = ValidateTransferContent(kind, mimeType, fileName, payload);
                    if (!val.valid) {
                        logger.Warn("[P2P] 内容格式校验失败: " + val.errorMessage);
                        recvRes = {TransferAckCode::FormatInvalid, val.errorMessage};
                    } else if (callbacks.onContentReceived) {
                        P2pIncomingContent incoming;
                        incoming.transferId = transferId;
                        incoming.kind = val.resolvedKind;
                        incoming.mimeType = val.resolvedMime;
                        incoming.fileName = val.sanitizedFileName;
                        incoming.bytes = std::move(payload);
                        recvRes = callbacks.onContentReceived(incoming);
                    }
                }

                const auto ackBytes = EncodeP2pTransferAck(
                    P2pTransferAck{transferId, recvRes.code, recvRes.detail});
                std::lock_guard<std::mutex> sendLock(clientSendMutex);
                if (!SendAll(sock, ackBytes.data(), ackBytes.size())) break;
                continue;
            }
            break;
        }

        {
            std::lock_guard<std::mutex> lock(stateMutex);
            if (clientSock == sock) {
                CloseClientSocketLocked();
            }
            if (awaitingAck) {
                auto failed = std::move(inFlightTask);
                awaitingAck = false;
                if (callbacks.onSendFinished) {
                    callbacks.onSendFinished(P2pSendOutcome{
                        false, failed.kind, failed.fileName, failed.bytes.size(), L"等待手机 P2P 确认期间连接断开"});
                }
            }
        }
        logger.Info("[P2P] 手机 TCP 直连会话已结束");
    }

    void WatchdogLoop() {
        while (!stopping.load()) {
            std::unique_lock<std::mutex> lock(stateMutex);
            stateCv.wait_for(lock, std::chrono::seconds(2), [&] { return stopping.load(); });
            if (stopping.load()) break;

            const auto now = std::chrono::steady_clock::now();

            // 检查等待手机建连超时的出站任务
            while (!pendingQueue.empty() && !peerAuthenticated.load() && now >= pendingQueue.front().deadline) {
                auto expired = std::move(pendingQueue.front());
                pendingQueue.pop_front();
                logger.Warn("[P2P] 等待手机建立高速直连超时: " + expired.fileName);
                if (callbacks.onSendFinished) {
                    callbacks.onSendFinished(P2pSendOutcome{
                        false, expired.kind, expired.fileName, expired.bytes.size(),
                        L"P2P 直连建立超时，请确认手机 Wi-Fi 已开启"});
                }
            }

            // 空闲超 90 秒且无在途任务时自动释放 Wi-Fi Direct 热点，保持零后台功耗
            if (!peerAuthenticated.load() && pendingQueue.empty() && !awaitingAck && wfdStarted) {
                const auto idleSec = std::chrono::duration_cast<std::chrono::seconds>(now - lastActivity).count();
                if (idleSec >= kIdleTimeoutSeconds) {
                    logger.Info("[P2P] 通道空闲超过 90 秒，自动关闭 Wi-Fi Direct 临时热点");
                    StopWfdLegacyApLocked();
                }
            }
        }
    }
};

P2pServer::P2pServer(RollingLogger& logger, P2pServerCallbacks callbacks)
    : impl_(std::make_unique<Impl>(logger, std::move(callbacks))) {}

P2pServer::~P2pServer() {
    Stop();
}

void P2pServer::HandleBleP2pRequest(const P2pRequestMessage& req) {
    P2pReadyMessage ready{};
    bool ok = false;
    {
        std::lock_guard<std::mutex> lock(impl_->stateMutex);
        ok = impl_->EnsureServerStartedLocked(ready);
        if (ok && !impl_->wfdStarted) {
            impl_->StartWfdLegacyApLocked();
            ready.ssid = impl_->wfdSsid;
            ready.passphrase = impl_->wfdPassphrase;
            EnumerateLocalIpv4(ready.goIps, ready.lanIps);
            if (impl_->wfdStarted && ready.goIps.empty()) {
                ready.goIps.push_back({192, 168, 137, 1});
            }
        }
    }

    if (ok && impl_->callbacks.onSendBleControl) {
        impl_->logger.Info(
            "[P2P] 收到手机建连请求 (reqId=" + std::to_string(req.requestId) +
            ")，已通过 BLE 回发 P2P_READY (port=" + std::to_string(ready.tcpPort) +
            ", lanIps=" + std::to_string(ready.lanIps.size()) +
            ", goIps=" + std::to_string(ready.goIps.size()) + ")");
        impl_->callbacks.onSendBleControl(kMsgTypeP2pReady, EncodeP2pReady(ready));
    } else if (!ok && impl_->callbacks.onSendBleControl) {
        P2pRejectMessage rej{req.requestId, 1, "Windows P2P server unavailable"};
        impl_->callbacks.onSendBleControl(kMsgTypeP2pReject, EncodeP2pReject(rej));
    }
}

void P2pServer::HandleBleP2pClose(const P2pCloseMessage& msg) {
    impl_->logger.Info("[P2P] 收到手机 P2P_CLOSE (sessionId=" + std::to_string(msg.sessionId) + ")");
    std::lock_guard<std::mutex> lock(impl_->stateMutex);
    impl_->CloseClientSocketLocked();
}

void P2pServer::NotifyBleDisconnected() {
    std::lock_guard<std::mutex> lock(impl_->stateMutex);
    if (!impl_->peerAuthenticated.load()) {
        impl_->FailPendingTasksLocked(L"蓝牙控制链路已断开，P2P 建连已取消");
    }
}

void P2pServer::SendContentToPeer(
    TransferContentKind kind,
    std::string mimeType,
    std::string fileName,
    std::vector<uint8_t> bytes) {
    const auto val = ValidateTransferContent(kind, mimeType, fileName, bytes);
    if (!val.valid) {
        if (impl_->callbacks.onSendFinished) {
            impl_->callbacks.onSendFinished(P2pSendOutcome{
                false, kind, fileName, bytes.size(), Utf8ToWide(val.errorMessage)});
        }
        return;
    }

    std::array<uint8_t, kP2pSha256Size> hash{};
    if (!ComputeSha256(bytes.data(), bytes.size(), hash)) {
        if (impl_->callbacks.onSendFinished) {
            impl_->callbacks.onSendFinished(P2pSendOutcome{
                false, val.resolvedKind, val.sanitizedFileName, bytes.size(), L"计算 SHA-256 校验码失败"});
        }
        return;
    }

    bool needNotifyBle = false;
    P2pReadyMessage ready{};
    {
        std::lock_guard<std::mutex> lock(impl_->stateMutex);
        if (!impl_->EnsureServerStartedLocked(ready)) {
            if (impl_->callbacks.onSendFinished) {
                impl_->callbacks.onSendFinished(P2pSendOutcome{
                    false, val.resolvedKind, val.sanitizedFileName, bytes.size(), L"启动本机 P2P 服务端失败"});
            }
            return;
        }

        Impl::OutgoingTask task;
        task.transferId = impl_->nextTransferId++;
        task.kind = val.resolvedKind;
        task.mimeType = val.resolvedMime;
        task.fileName = val.sanitizedFileName;
        task.bytes = std::move(bytes);
        task.sha256 = hash;
        task.deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(kPeerConnectTimeoutMs);
        impl_->pendingQueue.push_back(std::move(task));

        if (!impl_->peerAuthenticated.load()) {
            if (!impl_->wfdStarted) {
                impl_->StartWfdLegacyApLocked();
                ready.ssid = impl_->wfdSsid;
                ready.passphrase = impl_->wfdPassphrase;
                EnumerateLocalIpv4(ready.goIps, ready.lanIps);
                if (impl_->wfdStarted && ready.goIps.empty()) {
                    ready.goIps.push_back({192, 168, 137, 1});
                }
            }
            needNotifyBle = true;
        }
    }

    if (needNotifyBle) {
        if (impl_->callbacks.onSendBleControl) {
            impl_->logger.Info(
                "[P2P] 通道未建连，已通过 BLE 下发 P2P_READY 唤醒手机无感直连 (port=" +
                std::to_string(ready.tcpPort) + ")");
            impl_->callbacks.onSendBleControl(kMsgTypeP2pReady, EncodeP2pReady(ready));
        }
    } else {
        impl_->TryDispatchNextOutgoing();
    }
}

void P2pServer::Stop() {
    impl_->StopAll();
}

bool P2pServer::IsPeerConnected() const {
    return impl_->peerAuthenticated.load();
}

}  // namespace seamless
