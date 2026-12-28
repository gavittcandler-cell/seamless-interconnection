#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace seamless {

// BLE 控制信令 msgType（复用现有 8 字节帧头协议）
inline constexpr uint8_t kMsgTypeP2pRequest = 0x10;
inline constexpr uint8_t kMsgTypeP2pReady = 0x11;
inline constexpr uint8_t kMsgTypeP2pReject = 0x12;
inline constexpr uint8_t kMsgTypeP2pClose = 0x13;

// P2P TCP 握手与数据包常量
inline constexpr std::array<uint8_t, 4> kP2pHandshakeMagic = {'S', 'M', 'P', 'T'};
inline constexpr std::array<uint8_t, 4> kP2pHandshakeAckMagic = {'S', 'M', 'P', 'A'};
inline constexpr uint16_t kP2pProtocolVersion = 0x0001;
inline constexpr size_t kP2pAuthTokenSize = 16;
inline constexpr size_t kP2pSha256Size = 32;
inline constexpr size_t kP2pHandshakeSize = 28;
inline constexpr size_t kP2pHandshakeAckSize = 8;
inline constexpr uint64_t kP2pMaxPayloadBytes = 100ULL * 1024ULL * 1024ULL;  // 100 MB

enum class P2pPacketType : uint8_t {
    DataTransfer = 0x01,
    DataAck = 0x02,
    Ping = 0x03,
    Pong = 0x04,
};

enum class TransferContentKind : uint8_t {
    Text = 0x01,
    Image = 0x02,
    File = 0x03,
};

enum class TransferAckCode : uint8_t {
    Success = 0x00,
    ChecksumMismatch = 0x01,
    FormatInvalid = 0x02,
    WriteFailed = 0x03,
    SizeExceeded = 0x04,
};

struct P2pRequestMessage {
    uint32_t requestId = 0;
    uint8_t flags = 0x01;  // bit 0: prefer LAN fast path when available
};

struct P2pReadyMessage {
    uint32_t sessionId = 0;
    uint16_t tcpPort = 0;
    std::array<uint8_t, kP2pAuthTokenSize> authToken{};
    std::string ssid;
    std::string passphrase;
    std::vector<std::array<uint8_t, 4>> goIps;
    std::vector<std::array<uint8_t, 4>> lanIps;
};

struct P2pRejectMessage {
    uint32_t sessionId = 0;
    uint8_t errorCode = 1;
    std::string reason;
};

struct P2pCloseMessage {
    uint32_t sessionId = 0;
    uint8_t reasonCode = 0;
};

struct P2pHandshake {
    uint16_t version = kP2pProtocolVersion;
    uint16_t flags = 0;
    uint32_t sessionId = 0;
    std::array<uint8_t, kP2pAuthTokenSize> authToken{};
};

struct P2pTransferHeader {
    uint32_t transferId = 0;
    TransferContentKind contentKind = TransferContentKind::File;
    std::string mimeType;
    std::string fileName;
    uint64_t payloadSize = 0;
    std::array<uint8_t, kP2pSha256Size> sha256{};
};

struct P2pTransferAck {
    uint32_t transferId = 0;
    TransferAckCode code = TransferAckCode::Success;
    std::string detail;
};

// BLE 控制信令编解码
std::vector<uint8_t> EncodeP2pRequest(const P2pRequestMessage& msg);
bool DecodeP2pRequest(const std::vector<uint8_t>& payload, P2pRequestMessage& out);

std::vector<uint8_t> EncodeP2pReady(const P2pReadyMessage& msg);
bool DecodeP2pReady(const std::vector<uint8_t>& payload, P2pReadyMessage& out);

std::vector<uint8_t> EncodeP2pReject(const P2pRejectMessage& msg);
bool DecodeP2pReject(const std::vector<uint8_t>& payload, P2pRejectMessage& out);

std::vector<uint8_t> EncodeP2pClose(const P2pCloseMessage& msg);
bool DecodeP2pClose(const std::vector<uint8_t>& payload, P2pCloseMessage& out);

// P2P TCP 握手与包头编解码
std::vector<uint8_t> EncodeP2pHandshake(const P2pHandshake& hs);
bool DecodeP2pHandshake(const uint8_t* data, size_t len, P2pHandshake& out);

std::vector<uint8_t> EncodeP2pHandshakeAck(uint16_t status);
bool DecodeP2pHandshakeAck(const uint8_t* data, size_t len, uint16_t& outStatus);

// 编码 DATA_TRANSFER 头部（不含 payload 本体，方便流式发送）
std::vector<uint8_t> EncodeP2pTransferHeader(const P2pTransferHeader& hdr);

// 编码 DATA_ACK 完整帧（含 packetType）
std::vector<uint8_t> EncodeP2pTransferAck(const P2pTransferAck& ack);

// IPv4 工具
std::string FormatIpv4(const std::array<uint8_t, 4>& ip);
bool ParseIpv4(const std::string& text, std::array<uint8_t, 4>& outIp);

}  // namespace seamless
