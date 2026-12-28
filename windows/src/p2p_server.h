#pragma once

#include "p2p_protocol.h"
#include "rolling_logger.h"

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <vector>

namespace seamless {

struct P2pIncomingContent {
    uint32_t transferId = 0;
    TransferContentKind kind = TransferContentKind::File;
    std::string mimeType;
    std::string fileName;
    std::vector<uint8_t> bytes;
};

struct P2pReceiveResult {
    TransferAckCode code = TransferAckCode::Success;
    std::string detail;
};

struct P2pSendOutcome {
    bool success = false;
    TransferContentKind kind = TransferContentKind::File;
    std::string fileName;
    size_t rawBytes = 0;
    std::wstring detail;
};

struct P2pServerCallbacks {
    // 通过既有 BLE Notify 链路向手机发送 P2P 控制信令（0x11 READY / 0x12 REJECT / 0x13 CLOSE）
    std::function<void(uint8_t msgType, std::vector<uint8_t> payload)> onSendBleControl;
    // 收到手机通过 P2P 发来的已校验内容（文本/图片/文件）
    std::function<P2pReceiveResult(const P2pIncomingContent& content)> onContentReceived;
    // 电脑 -> 手机 P2P 传输完成回调
    std::function<void(const P2pSendOutcome& outcome)> onSendFinished;
};

class P2pServer {
public:
    P2pServer(RollingLogger& logger, P2pServerCallbacks callbacks);
    ~P2pServer();

    P2pServer(const P2pServer&) = delete;
    P2pServer& operator=(const P2pServer&) = delete;

    // 响应手机通过 BLE 发来的 P2P 建连请求（0x10），启动或复用本机 P2P 服务端并回发 READY（0x11）
    void HandleBleP2pRequest(const P2pRequestMessage& req);

    // 响应手机通过 BLE 发来的 P2P 关闭通知（0x13）
    void HandleBleP2pClose(const P2pCloseMessage& msg);

    // BLE 链路断开时清理未完成的等待态
    void NotifyBleDisconnected();

    // 电脑 -> 手机主动发起 P2P 传输（若未建连则自动通过 BLE 下发 READY 唤醒手机无感建连）
    void SendContentToPeer(
        TransferContentKind kind,
        std::string mimeType,
        std::string fileName,
        std::vector<uint8_t> bytes);

    // 停止全部 P2P 资源（TCP 监听、活跃连接、Wi-Fi Direct 广播）
    void Stop();

    bool IsPeerConnected() const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

}  // namespace seamless
