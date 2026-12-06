package org.cosinus.launchertv.airplay.protocol;

/** Parses the variable length RTP header used by AirPlay audio packets. */
final class RtpPacket {

    final int payloadOffset;
    final int payloadLength;
    final int sequence;
    final long timestamp;

    private RtpPacket(int payloadOffset, int payloadLength,
            int sequence, long timestamp) {
        this.payloadOffset = payloadOffset;
        this.payloadLength = payloadLength;
        this.sequence = sequence;
        this.timestamp = timestamp;
    }

    static RtpPacket parse(byte[] packet, int offset, int length) {
        if (packet == null || offset < 0 || length < 12 || offset > packet.length - length) {
            return null;
        }
        if ((packet[offset] & 0xC0) != 0x80) {
            return null;
        }
        int headerLength = 12 + (packet[offset] & 0x0F) * 4;
        if (headerLength > length) {
            return null;
        }
        if ((packet[offset] & 0x10) != 0) {
            if (length - headerLength < 4) {
                return null;
            }
            int extensionWords = ((packet[offset + headerLength + 2] & 0xFF) << 8)
                    | (packet[offset + headerLength + 3] & 0xFF);
            int extensionLength = 4 + extensionWords * 4;
            if (extensionLength > length - headerLength) {
                return null;
            }
            headerLength += extensionLength;
        }
        int paddingLength = 0;
        if ((packet[offset] & 0x20) != 0) {
            paddingLength = packet[offset + length - 1] & 0xFF;
            if (paddingLength == 0 || paddingLength > length - headerLength) {
                return null;
            }
        }
        int payloadLength = length - headerLength - paddingLength;
        int sequence = ((packet[offset + 2] & 0xFF) << 8) | (packet[offset + 3] & 0xFF);
        long timestamp = ((packet[offset + 4] & 0xFFL) << 24)
                | ((packet[offset + 5] & 0xFFL) << 16)
                | ((packet[offset + 6] & 0xFFL) << 8)
                | (packet[offset + 7] & 0xFFL);
        return new RtpPacket(offset + headerLength, payloadLength, sequence, timestamp);
    }
}
