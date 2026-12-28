#include "p2p_protocol.h"

#include <algorithm>
#include <cstdio>

namespace seamless {

namespace {

void AppendBe16(std::vector<uint8_t>& buf, uint16_t v) {
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
}

void AppendBe32(std::vector<uint8_t>& buf, uint32_t v) {
    buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
}

void AppendBe64(std::vector<uint8_t>& buf, uint64_t v) {
    for (int shift = 56; shift >= 0; shift -= 8) {
        buf.push_back(static_cast<uint8_t>((v >> shift) & 0xFF));
    }
}

uint16_t ReadBe16(const uint8_t* p) {
    return static_cast<uint16_t>((static_cast<uint16_t>(p[0]) << 8) | p[1]);
}

uint32_t ReadBe32(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) |
           static_cast<uint32_t>(p[3]);
}

}  // namespace

std::vector<uint8_t> EncodeP2pRequest(const P2pRequestMessage& msg) {
    std::vector<uint8_t> out;
    out.reserve(5);
    AppendBe32(out, msg.requestId);
    out.push_back(msg.flags);
    return out;
}

bool DecodeP2pRequest(const std::vector<uint8_t>& payload, P2pRequestMessage& out) {
    if (payload.size() < 5) {
        return false;
    }
    out.requestId = ReadBe32(payload.data());
    out.flags = payload[4];
    return true;
}

std::vector<uint8_t> EncodeP2pReady(const P2pReadyMessage& msg) {
    std::vector<uint8_t> out;
    const size_t ssidLen = std::min<size_t>(msg.ssid.size(), 64);
    const size_t passLen = std::min<size_t>(msg.passphrase.size(), 64);
    const size_t goCount = std::min<size_t>(msg.goIps.size(), 8);
    const size_t lanCount = std::min<size_t>(msg.lanIps.size(), 8);

    out.reserve(24 + ssidLen + passLen + (goCount + lanCount) * 4);
    AppendBe32(out, msg.sessionId);
    AppendBe16(out, msg.tcpPort);
    out.insert(out.end(), msg.authToken.begin(), msg.authToken.end());

    out.push_back(static_cast<uint8_t>(ssidLen));
    out.insert(out.end(), msg.ssid.begin(), msg.ssid.begin() + static_cast<std::ptrdiff_t>(ssidLen));

    out.push_back(static_cast<uint8_t>(passLen));
    out.insert(out.end(), msg.passphrase.begin(), msg.passphrase.begin() + static_cast<std::ptrdiff_t>(passLen));

    out.push_back(static_cast<uint8_t>(goCount));
    for (size_t i = 0; i < goCount; ++i) {
        out.insert(out.end(), msg.goIps[i].begin(), msg.goIps[i].end());
    }

    out.push_back(static_cast<uint8_t>(lanCount));
    for (size_t i = 0; i < lanCount; ++i) {
        out.insert(out.end(), msg.lanIps[i].begin(), msg.lanIps[i].end());
    }
    return out;
}

bool DecodeP2pReady(const std::vector<uint8_t>& payload, P2pReadyMessage& out) {
    if (payload.size() < 4 + 2 + kP2pAuthTokenSize + 4) {
        return false;
    }
    size_t pos = 0;
    out = P2pReadyMessage{};
    out.sessionId = ReadBe32(payload.data() + pos);
    pos += 4;
    out.tcpPort = ReadBe16(payload.data() + pos);
    pos += 2;
    std::copy_n(payload.data() + pos, kP2pAuthTokenSize, out.authToken.begin());
    pos += kP2pAuthTokenSize;

    if (pos >= payload.size()) return false;
    const size_t ssidLen = payload[pos++];
    if (pos + ssidLen > payload.size()) return false;
    out.ssid.assign(reinterpret_cast<const char*>(payload.data() + pos), ssidLen);
    pos += ssidLen;

    if (pos >= payload.size()) return false;
    const size_t passLen = payload[pos++];
    if (pos + passLen > payload.size()) return false;
    out.passphrase.assign(reinterpret_cast<const char*>(payload.data() + pos), passLen);
    pos += passLen;

    if (pos >= payload.size()) return false;
    const size_t goCount = payload[pos++];
    if (pos + goCount * 4 > payload.size()) return false;
    out.goIps.reserve(goCount);
    for (size_t i = 0; i < goCount; ++i) {
        std::array<uint8_t, 4> ip{};
        std::copy_n(payload.data() + pos, 4, ip.begin());
        pos += 4;
        out.goIps.push_back(ip);
    }

    if (pos >= payload.size()) return false;
    const size_t lanCount = payload[pos++];
    if (pos + lanCount * 4 > payload.size()) return false;
    out.lanIps.reserve(lanCount);
    for (size_t i = 0; i < lanCount; ++i) {
        std::array<uint8_t, 4> ip{};
        std::copy_n(payload.data() + pos, 4, ip.begin());
        pos += 4;
        out.lanIps.push_back(ip);
    }
    return out.tcpPort > 0;
}

std::vector<uint8_t> EncodeP2pReject(const P2pRejectMessage& msg) {
    std::vector<uint8_t> out;
    const size_t reasonLen = std::min<size_t>(msg.reason.size(), 200);
    out.reserve(6 + reasonLen);
    AppendBe32(out, msg.sessionId);
    out.push_back(msg.errorCode);
    out.push_back(static_cast<uint8_t>(reasonLen));
    out.insert(out.end(), msg.reason.begin(), msg.reason.begin() + static_cast<std::ptrdiff_t>(reasonLen));
    return out;
}

bool DecodeP2pReject(const std::vector<uint8_t>& payload, P2pRejectMessage& out) {
    if (payload.size() < 6) {
        return false;
    }
    out = P2pRejectMessage{};
    out.sessionId = ReadBe32(payload.data());
    out.errorCode = payload[4];
    const size_t reasonLen = payload[5];
    if (6 + reasonLen > payload.size()) {
        return false;
    }
    out.reason.assign(reinterpret_cast<const char*>(payload.data() + 6), reasonLen);
    return true;
}

std::vector<uint8_t> EncodeP2pClose(const P2pCloseMessage& msg) {
    std::vector<uint8_t> out;
    out.reserve(5);
    AppendBe32(out, msg.sessionId);
    out.push_back(msg.reasonCode);
    return out;
}

bool DecodeP2pClose(const std::vector<uint8_t>& payload, P2pCloseMessage& out) {
    if (payload.size() < 5) {
        return false;
    }
    out.sessionId = ReadBe32(payload.data());
    out.reasonCode = payload[4];
    return true;
}

std::vector<uint8_t> EncodeP2pHandshake(const P2pHandshake& hs) {
    std::vector<uint8_t> out;
    out.reserve(kP2pHandshakeSize);
    out.insert(out.end(), kP2pHandshakeMagic.begin(), kP2pHandshakeMagic.end());
    AppendBe16(out, hs.version);
    AppendBe16(out, hs.flags);
    AppendBe32(out, hs.sessionId);
    out.insert(out.end(), hs.authToken.begin(), hs.authToken.end());
    return out;
}

bool DecodeP2pHandshake(const uint8_t* data, size_t len, P2pHandshake& out) {
    if (!data || len < kP2pHandshakeSize) {
        return false;
    }
    if (!std::equal(kP2pHandshakeMagic.begin(), kP2pHandshakeMagic.end(), data)) {
        return false;
    }
    out.version = ReadBe16(data + 4);
    out.flags = ReadBe16(data + 6);
    out.sessionId = ReadBe32(data + 8);
    std::copy_n(data + 12, kP2pAuthTokenSize, out.authToken.begin());
    return out.version == kP2pProtocolVersion;
}

std::vector<uint8_t> EncodeP2pHandshakeAck(uint16_t status) {
    std::vector<uint8_t> out;
    out.reserve(kP2pHandshakeAckSize);
    out.insert(out.end(), kP2pHandshakeAckMagic.begin(), kP2pHandshakeAckMagic.end());
    AppendBe16(out, status);
    AppendBe16(out, 0);
    return out;
}

bool DecodeP2pHandshakeAck(const uint8_t* data, size_t len, uint16_t& outStatus) {
    if (!data || len < kP2pHandshakeAckSize) {
        return false;
    }
    if (!std::equal(kP2pHandshakeAckMagic.begin(), kP2pHandshakeAckMagic.end(), data)) {
        return false;
    }
    outStatus = ReadBe16(data + 4);
    return true;
}

std::vector<uint8_t> EncodeP2pTransferHeader(const P2pTransferHeader& hdr) {
    std::vector<uint8_t> out;
    const size_t mimeLen = std::min<size_t>(hdr.mimeType.size(), 255);
    const size_t nameLen = std::min<size_t>(hdr.fileName.size(), 512);
    out.reserve(1 + 4 + 1 + 2 + mimeLen + 2 + nameLen + 8 + kP2pSha256Size);
    out.push_back(static_cast<uint8_t>(P2pPacketType::DataTransfer));
    AppendBe32(out, hdr.transferId);
    out.push_back(static_cast<uint8_t>(hdr.contentKind));
    AppendBe16(out, static_cast<uint16_t>(mimeLen));
    out.insert(out.end(), hdr.mimeType.begin(), hdr.mimeType.begin() + static_cast<std::ptrdiff_t>(mimeLen));
    AppendBe16(out, static_cast<uint16_t>(nameLen));
    out.insert(out.end(), hdr.fileName.begin(), hdr.fileName.begin() + static_cast<std::ptrdiff_t>(nameLen));
    AppendBe64(out, hdr.payloadSize);
    out.insert(out.end(), hdr.sha256.begin(), hdr.sha256.end());
    return out;
}

std::vector<uint8_t> EncodeP2pTransferAck(const P2pTransferAck& ack) {
    std::vector<uint8_t> out;
    const size_t detailLen = std::min<size_t>(ack.detail.size(), 512);
    out.reserve(1 + 4 + 1 + 2 + detailLen);
    out.push_back(static_cast<uint8_t>(P2pPacketType::DataAck));
    AppendBe32(out, ack.transferId);
    out.push_back(static_cast<uint8_t>(ack.code));
    AppendBe16(out, static_cast<uint16_t>(detailLen));
    out.insert(out.end(), ack.detail.begin(), ack.detail.begin() + static_cast<std::ptrdiff_t>(detailLen));
    return out;
}

std::string FormatIpv4(const std::array<uint8_t, 4>& ip) {
    char buf[32]{};
    std::snprintf(buf, sizeof(buf), "%u.%u.%u.%u", ip[0], ip[1], ip[2], ip[3]);
    return std::string(buf);
}

bool ParseIpv4(const std::string& text, std::array<uint8_t, 4>& outIp) {
    unsigned int parts[4]{};
    int partIdx = 0;
    size_t pos = 0;
    while (pos <= text.size() && partIdx < 4) {
        size_t dot = text.find('.', pos);
        if (dot == std::string::npos) dot = text.size();
        if (dot == pos || dot - pos > 3) return false;
        unsigned int val = 0;
        for (size_t i = pos; i < dot; ++i) {
            if (text[i] < '0' || text[i] > '9') return false;
            val = val * 10 + static_cast<unsigned int>(text[i] - '0');
        }
        if (val > 255) return false;
        parts[partIdx++] = val;
        if (dot == text.size()) {
            pos = text.size() + 1;
            break;
        }
        pos = dot + 1;
    }
    if (partIdx != 4 || pos != text.size() + 1) {
        return false;
    }
    outIp = {
        static_cast<uint8_t>(parts[0]),
        static_cast<uint8_t>(parts[1]),
        static_cast<uint8_t>(parts[2]),
        static_cast<uint8_t>(parts[3])};
    return true;
}

}  // namespace seamless
