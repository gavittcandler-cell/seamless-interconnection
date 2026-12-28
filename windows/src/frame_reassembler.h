#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace seamless {

inline constexpr uint8_t kProtocolVersion = 0x01;
inline constexpr uint8_t kMsgTypeClipboardText = 0x01;
inline constexpr uint8_t kMsgTypeClipboardAck = 0x02;
inline constexpr size_t kFrameHeaderSize = 8;
inline constexpr size_t kAckPayloadSize = 3;
inline constexpr uint8_t kAckResultSuccess = 0x00;
inline constexpr uint8_t kAckResultWriteFailed = 0x01;
inline constexpr size_t kMaxMessageBytes = 16 * 1024;  // 16 KB (16,384 bytes)
inline constexpr uint64_t kHalfPacketTimeoutMs = 5000;

struct AckPayload {
    uint16_t ackedMsgId = 0;
    uint8_t resultCode = kAckResultWriteFailed;
};

struct FrameHeader {
    uint8_t version = 0;
    uint8_t msgType = 0;
    uint16_t msgId = 0;
    uint16_t chunkIndex = 0;
    uint16_t totalChunks = 0;
};

enum class FeedStatus {
    InProgress,
    Completed,
    DroppedInvalid,
    DroppedMismatch,
    DroppedOverflow,
};

struct FeedResult {
    FeedStatus status = FeedStatus::DroppedInvalid;
    uint8_t msgType = 0;
    uint16_t msgId = 0;
    uint16_t chunkIndex = 0;
    uint16_t totalChunks = 0;
    std::vector<uint8_t> payload;
};

// 解析 8 字节大端序帧头；若长度不足或字段非法返回 false
bool ParseFrameHeader(const std::vector<uint8_t>& frame, FrameHeader& outHeader);

// 解析应用层接收回执载荷（3 字节：2 字节大端序 ackedMsgId + 1 字节 resultCode）
bool ParseAckPayload(const std::vector<uint8_t>& payload, AckPayload& outAck);

// 构造应用层接收回执载荷（供单测使用）
std::vector<uint8_t> BuildAckPayload(uint16_t ackedMsgId, uint8_t resultCode);

// 按 8 字节大端序帧头将消息切片编码为帧列表（供单测及后续双向扩展复用）
std::vector<std::vector<uint8_t>> EncodeMessageFrames(
    const std::vector<uint8_t>& payload,
    uint16_t msgId,
    size_t maxFrameBytes,
    uint8_t msgType = kMsgTypeClipboardText);

// 单缓冲区按序帧重组器（面向「一台手机对应多台电脑」定位）
class FrameReassembler {
public:
    explicit FrameReassembler(uint64_t timeoutMs = kHalfPacketTimeoutMs);

    // 喂入一帧 GATT 写入字节；nowMs 为单调毫秒时间戳
    FeedResult FeedFrame(const std::vector<uint8_t>& frame, uint64_t nowMs);

    // 断线或服务重建时清空未完成半包
    void Reset();

    bool HasActiveBuffer() const { return active_; }
    size_t BufferedBytes() const { return buffer_.size(); }

private:
    uint64_t timeoutMs_ = kHalfPacketTimeoutMs;
    bool active_ = false;
    uint8_t activeMsgType_ = 0;
    uint16_t activeMsgId_ = 0;
    uint16_t activeTotalChunks_ = 0;
    uint16_t expectedChunkIndex_ = 0;
    uint64_t lastActivityMs_ = 0;
    std::vector<uint8_t> buffer_;
};

}  // namespace seamless
