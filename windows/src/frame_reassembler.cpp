#include "frame_reassembler.h"

#include <algorithm>

namespace seamless {

namespace {

uint16_t ReadBe16(const uint8_t* ptr) {
    return static_cast<uint16_t>(
        (static_cast<uint16_t>(ptr[0]) << 8) | static_cast<uint16_t>(ptr[1]));
}

void WriteBe16(uint8_t* ptr, uint16_t value) {
    ptr[0] = static_cast<uint8_t>((value >> 8) & 0xFF);
    ptr[1] = static_cast<uint8_t>(value & 0xFF);
}

}  // namespace

bool ParseFrameHeader(const std::vector<uint8_t>& frame, FrameHeader& outHeader) {
    if (frame.size() < kFrameHeaderSize) {
        return false;
    }
    outHeader.version = frame[0];
    outHeader.msgType = frame[1];
    outHeader.msgId = ReadBe16(frame.data() + 2);
    outHeader.chunkIndex = ReadBe16(frame.data() + 4);
    outHeader.totalChunks = ReadBe16(frame.data() + 6);

    if (outHeader.version != kProtocolVersion) {
        return false;
    }
    if (outHeader.totalChunks == 0 || outHeader.chunkIndex >= outHeader.totalChunks) {
        return false;
    }
    return true;
}

bool ParseAckPayload(const std::vector<uint8_t>& payload, AckPayload& outAck) {
    if (payload.size() != kAckPayloadSize) {
        return false;
    }
    outAck.ackedMsgId = ReadBe16(payload.data());
    outAck.resultCode = payload[2];
    return true;
}

std::vector<uint8_t> BuildAckPayload(uint16_t ackedMsgId, uint8_t resultCode) {
    std::vector<uint8_t> out(kAckPayloadSize);
    WriteBe16(out.data(), ackedMsgId);
    out[2] = resultCode;
    return out;
}

std::vector<std::vector<uint8_t>> EncodeMessageFrames(
    const std::vector<uint8_t>& payload,
    uint16_t msgId,
    size_t maxFrameBytes,
    uint8_t msgType) {
    std::vector<std::vector<uint8_t>> frames;
    if (payload.empty() || payload.size() > kMaxMessageBytes) {
        return frames;
    }
    if (maxFrameBytes <= kFrameHeaderSize) {
        return frames;
    }

    const size_t maxChunkPayload = maxFrameBytes - kFrameHeaderSize;
    const size_t totalChunksSize = (payload.size() + maxChunkPayload - 1) / maxChunkPayload;
    if (totalChunksSize == 0 || totalChunksSize > 65535) {
        return frames;
    }

    const uint16_t totalChunks = static_cast<uint16_t>(totalChunksSize);
    frames.reserve(totalChunks);

    size_t offset = 0;
    for (uint16_t idx = 0; idx < totalChunks; ++idx) {
        const size_t chunkLen = std::min(maxChunkPayload, payload.size() - offset);
        std::vector<uint8_t> frame(kFrameHeaderSize + chunkLen);
        frame[0] = kProtocolVersion;
        frame[1] = msgType;
        WriteBe16(frame.data() + 2, msgId);
        WriteBe16(frame.data() + 4, idx);
        WriteBe16(frame.data() + 6, totalChunks);
        std::copy_n(payload.data() + offset, chunkLen, frame.data() + kFrameHeaderSize);
        frames.push_back(std::move(frame));
        offset += chunkLen;
    }
    return frames;
}

FrameReassembler::FrameReassembler(uint64_t timeoutMs)
    : timeoutMs_(timeoutMs) {}

void FrameReassembler::Reset() {
    active_ = false;
    activeMsgType_ = 0;
    activeMsgId_ = 0;
    activeTotalChunks_ = 0;
    expectedChunkIndex_ = 0;
    lastActivityMs_ = 0;
    buffer_.clear();
}

FeedResult FrameReassembler::FeedFrame(const std::vector<uint8_t>& frame, uint64_t nowMs) {
    FeedResult result;

    FrameHeader header;
    if (!ParseFrameHeader(frame, header)) {
        result.status = FeedStatus::DroppedInvalid;
        return result;
    }

    const size_t chunkPayloadLen = frame.size() - kFrameHeaderSize;
    if (chunkPayloadLen == 0) {
        result.status = FeedStatus::DroppedInvalid;
        return result;
    }

    result.msgType = header.msgType;
    result.msgId = header.msgId;
    result.chunkIndex = header.chunkIndex;
    result.totalChunks = header.totalChunks;

    // 超过半包超时时间时自动清理旧残包
    if (active_ && nowMs >= lastActivityMs_ && (nowMs - lastActivityMs_) > timeoutMs_) {
        Reset();
    }

    // 首帧（chunkIndex == 0）无条件重置缓冲区，开启一条新消息
    if (header.chunkIndex == 0) {
        Reset();
        if (chunkPayloadLen > kMaxMessageBytes) {
            result.status = FeedStatus::DroppedOverflow;
            return result;
        }
        active_ = true;
        activeMsgType_ = header.msgType;
        activeMsgId_ = header.msgId;
        activeTotalChunks_ = header.totalChunks;
        expectedChunkIndex_ = 1;
        lastActivityMs_ = nowMs;
        buffer_.assign(frame.begin() + static_cast<std::ptrdiff_t>(kFrameHeaderSize), frame.end());

        if (activeTotalChunks_ == 1) {
            result.payload = std::move(buffer_);
            Reset();
            result.status = FeedStatus::Completed;
            return result;
        }
        result.status = FeedStatus::InProgress;
        return result;
    }

    // 后续帧必须与当前活跃缓冲区的 msgId、msgType、totalChunks 及期望序号严格匹配
    if (!active_ ||
        header.msgId != activeMsgId_ ||
        header.msgType != activeMsgType_ ||
        header.totalChunks != activeTotalChunks_ ||
        header.chunkIndex != expectedChunkIndex_) {
        result.status = FeedStatus::DroppedMismatch;
        return result;
    }

    if (buffer_.size() + chunkPayloadLen > kMaxMessageBytes) {
        Reset();
        result.status = FeedStatus::DroppedOverflow;
        return result;
    }

    buffer_.insert(
        buffer_.end(),
        frame.begin() + static_cast<std::ptrdiff_t>(kFrameHeaderSize),
        frame.end());
    ++expectedChunkIndex_;
    lastActivityMs_ = nowMs;

    if (expectedChunkIndex_ == activeTotalChunks_) {
        result.payload = std::move(buffer_);
        Reset();
        result.status = FeedStatus::Completed;
        return result;
    }

    result.status = FeedStatus::InProgress;
    return result;
}

}  // namespace seamless
