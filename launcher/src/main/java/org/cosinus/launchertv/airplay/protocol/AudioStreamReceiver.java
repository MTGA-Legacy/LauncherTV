package org.cosinus.launchertv.airplay.protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;

/**
 * Receives RTP audio on UDP, reorders and deduplicates packets, asks the sender to resend missing
 * ones on the control channel, decrypts, and passes frames on in sequence order.
 */
final class AudioStreamReceiver {

    private static final String TAG = "Audio";
    private static final int SLOT_COUNT = 1024;
    private static final int RESET_DISTANCE = 512;

    private final MediaKeys.AudioDecryptor decryptor;
    private final ReceiverListener listener;
    private final PtpClockMapper ptpClockMapper;
    private final TimingClient timingClient;
    private final InetAddress clientAddress;
    private final int clientControlPort;
    /** How many packets may queue behind a missing one before it is given up. */
    private final int reorderWindow;

    private final DatagramSocket dataSocket;
    private final DatagramSocket controlSocket;
    private Thread dataThread;
    private Thread controlThread;
    private volatile boolean running;

    private final Packet[] slots = new Packet[SLOT_COUNT];
    private final int[] slotSequence = new int[SLOT_COUNT];
    private final long[] slotTimestamp = new long[SLOT_COUNT];
    private boolean initialized;
    private int nextSequence;
    private int highestSequence;
    private int resendSequence;

    private long packetsDelivered;
    private long packetsSkipped;
    private long resendsRequested;
    private long packetsReceived;
    private long lastReport;
    private long lastPtpAnnounceLogNanos;
    private long lastNtpSyncLogNanos;

    AudioStreamReceiver(MediaKeys.AudioDecryptor decryptor, ReceiverListener listener,
                        InetAddress clientAddress, int clientControlPort, int reorderWindow,
                        PtpClockMapper ptpClockMapper, TimingClient timingClient) throws IOException {
        this.decryptor = decryptor;
        this.listener = listener;
        this.ptpClockMapper = ptpClockMapper;
        this.timingClient = timingClient;
        this.clientAddress = clientAddress;
        this.clientControlPort = clientControlPort;
        this.reorderWindow = reorderWindow;
        dataSocket = new DatagramSocket(new InetSocketAddress(0));
        dataSocket.setReceiveBufferSize(1024 * 1024);
        dataSocket.setSoTimeout(1000);
        controlSocket = new DatagramSocket(new InetSocketAddress(0));
        controlSocket.setSoTimeout(1000);
    }

    int dataPort() {
        return dataSocket.getLocalPort();
    }

    int controlPort() {
        return controlSocket.getLocalPort();
    }

    void start() {
        running = true;
        dataThread = new Thread(new Runnable() {
            @Override
            public void run() {
                receive(dataSocket, false);
            }
        }, "AudioData");
        dataThread.setPriority(Thread.MAX_PRIORITY);
        controlThread = new Thread(new Runnable() {
            @Override
            public void run() {
                receive(controlSocket, true);
            }
        }, "AudioControl");
        dataThread.start();
        controlThread.start();
    }

    boolean isRunning() {
        return running;
    }

    void stop() {
        if (!running) {
            return;
        }
        running = false;
        dataSocket.close();
        controlSocket.close();
        if (dataThread != null) dataThread.interrupt();
        if (controlThread != null) controlThread.interrupt();
        ReceiverLog.i(TAG, "Audio stopped: delivered " + packetsDelivered + ", skipped " + packetsSkipped
                + ", resend requests " + resendsRequested);
    }

    /** Discards queued packets; the next packet received restarts the sequence. */
    synchronized void flush() {
        flush(-1);
    }

    /** Discards queued packets and, when supplied, starts at the sender's FLUSH sequence. */
    synchronized void flush(int firstSequence) {
        for (int i = 0; i < SLOT_COUNT; i++) {
            slots[i] = null;
        }
        if (firstSequence >= 0) {
            initialized = true;
            nextSequence = firstSequence & 0xFFFF;
            highestSequence = (nextSequence - 1) & 0xFFFF;
            resendSequence = nextSequence;
        } else {
            initialized = false;
        }
    }

    private void receive(DatagramSocket socket, boolean control) {
        byte[] buffer = new byte[2048];
        while (running) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            } catch (SocketTimeoutException timeout) {
                continue;
            } catch (IOException error) {
                if (running) ReceiverLog.w(TAG, "Receive failed: " + error);
                continue;
            }
            long packetReceivedNanos = System.nanoTime();
            int length = packet.getLength();
            if (length < 12) {
                continue;
            }
            // Audio data and RTCP control packets belong to the RTSP session's
            // sender. Ignore unrelated multicast or stale-session traffic before
            // it can affect sequence state or trigger a retransmit response.
            if (!clientAddress.equals(packet.getAddress())) {
                continue;
            }
            int packetType = buffer[1] & 0xFF;
            int type = packetType & 0x7F;
            if (control) {
                if (packetType == 0xD7) {
                    receivePtpAnnounce(buffer, length, packetReceivedNanos);
                } else if (packetType == 0xD4) {
                    receiveNtpAnnounce(buffer, length, packetReceivedNanos);
                } else if (type == 0x56 && length >= 16) {
                    // Resent packet: the original RTP packet follows a 4-byte header.
                    enqueue(buffer, 4, length - 4);
                }
                continue;
            }
            if (type == 0x60 || type == 0x61) {
                packetsReceived++;
                enqueue(buffer, 0, length);
            }
        }
    }

    /** Reads the AirPlay PTP time announcement for clock diagnostics. */
    private void receivePtpAnnounce(byte[] packet, int length, long localReceiveNanos) {
        if (length < 28 || ((packet[0] & 0xC0) != 0x80)) {
            return;
        }

        long senderRtpTimestamp = readUnsignedInt(packet, 4);
        // AirPlay 2 PTP announce carries the sender's monotonic clock as a
        // big-endian 64-bit nanosecond value at bytes 8..15. It is not the
        // 32.32 fixed-point timestamp used by the legacy NTP packet.
        long senderPtpNanos = readLong(packet, 8);
        long playAtRtpTimestamp = readUnsignedInt(packet, 16);
        long clockIdentity = readLong(packet, 20);
        ptpClockMapper.observe(clockIdentity, senderPtpNanos, localReceiveNanos);
        Long localSyncTime = ptpClockMapper.toLocalMonotonicNanos(clockIdentity,
                senderPtpNanos / 1000000000L,
                ((senderPtpNanos % 1000000000L) << 32) / 1000000000L);
        if (localSyncTime != null) {
            // The first RTP timestamp is the no-latency reference. Audio RTP
            // timestamps may be shifted into the future by the sender's
            // output latency, so anchor that reference and let the queued
            // frames naturally wait for the shift.
            listener.onAudioSyncAnchor(senderRtpTimestamp, localSyncTime);
        }
        long now = localReceiveNanos;
        if (lastPtpAnnounceLogNanos == 0 || now - lastPtpAnnounceLogNanos >= 5000000000L) {
            lastPtpAnnounceLogNanos = now;
            ReceiverLog.i(TAG, "AirPlay PTP announce: senderRtp=" + senderRtpTimestamp
                    + " ptpNanos=" + senderPtpNanos + " playAtRtp=" + playAtRtpTimestamp
                    + " clockIdentity=" + ReceiverLog.hex(packet, 20, 8));
        }
    }

    /** Uses a fresh AirPlay 1 NTP offset to refine the RTP playback clock. */
    private void receiveNtpAnnounce(byte[] packet, int length, long localReceiveNanos) {
        if (length < 20 || (packet[0] & 0xC0) != 0x80) {
            return;
        }
        long senderRtpTimestamp = readUnsignedInt(packet, 4);
        long senderNtpTimestamp = readLong(packet, 8);
        long playAtRtpTimestamp = readUnsignedInt(packet, 16);
        Long localPlayTime = timingClient == null
                ? null : timingClient.toLocalMonotonicNanos(senderNtpTimestamp);
        if (localPlayTime != null) {
            // AirPlay's first RTP field is the no-latency reference; the
            // second field is the timestamp carried by the audio packets.
            listener.onAudioSyncAnchor(senderRtpTimestamp, localPlayTime);
        }
        long now = localReceiveNanos;
        if (lastNtpSyncLogNanos == 0 || now - lastNtpSyncLogNanos >= 5000000000L) {
            lastNtpSyncLogNanos = now;
            ReceiverLog.i(TAG, "AirPlay NTP announce: senderRtp=" + senderRtpTimestamp
                    + " playAtRtp=" + playAtRtpTimestamp + " localClock="
                    + (localPlayTime != null ? "synchronized" : "arrival-fallback"));
        }
    }

    private static long readUnsignedInt(byte[] data, int offset) {
        return ((data[offset] & 0xFFL) << 24)
                | ((data[offset + 1] & 0xFFL) << 16)
                | ((data[offset + 2] & 0xFFL) << 8)
                | (data[offset + 3] & 0xFFL);
    }

    private static long readLong(byte[] data, int offset) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (data[offset + i] & 0xFFL);
        }
        return value;
    }

    private synchronized void enqueue(byte[] packet, int offset, int length) {
        if (length < 12) {
            return;
        }
        int sequence = ((packet[offset + 2] & 0xFF) << 8) | (packet[offset + 3] & 0xFF);
        long timestamp = ((packet[offset + 4] & 0xFFL) << 24) | ((packet[offset + 5] & 0xFFL) << 16)
                | ((packet[offset + 6] & 0xFFL) << 8) | (packet[offset + 7] & 0xFFL);

        if (!initialized) {
            initialized = true;
            nextSequence = sequence;
            highestSequence = sequence;
            resendSequence = sequence;
        }
        int distance = (short) (sequence - nextSequence);
        if (distance < 0) {
            return; // duplicate (AAC-ELD frames are sent redundantly) or too late
        }
        if (distance >= RESET_DISTANCE) {
            ReceiverLog.w(TAG, "Sequence jumped from " + nextSequence + " to " + sequence + ", resetting");
            flush();
            initialized = true;
            nextSequence = sequence;
            highestSequence = sequence;
            resendSequence = sequence;
        }
        int slot = sequence % SLOT_COUNT;
        if (slots[slot] != null && slotSequence[slot] == sequence) {
            return;
        }
        int payloadLength = length - 12;
        byte[] redundancyHeader = null;
        boolean redundant = (packet[offset + 1] & 0x7f) == 0x61;
        if (redundant) {
            int headerLength = rfc2198HeaderLength(packet, offset + 12, payloadLength);
            if (headerLength < 0) {
                return;
            }
            redundancyHeader = new byte[headerLength];
            System.arraycopy(packet, offset + 12, redundancyHeader, 0, headerLength);
            payloadLength -= headerLength;
        }
        int payloadOffset = offset + 12 + (redundancyHeader == null ? 0 : redundancyHeader.length);
        byte[] tag = null;
        byte[] nonce = null;
        byte[] aad = null;
        if (decryptor.isChaCha()) {
            if (payloadLength < 24) {
                return;
            }
            payloadLength -= 24;
            tag = new byte[16];
            nonce = new byte[8];
            aad = new byte[8];
            System.arraycopy(packet, offset + 4, aad, 0, aad.length);
            System.arraycopy(packet, payloadOffset + payloadLength, tag, 0, tag.length);
            System.arraycopy(packet, payloadOffset + payloadLength + tag.length, nonce, 0, nonce.length);
        }
        byte[] payload = new byte[payloadLength];
        System.arraycopy(packet, payloadOffset, payload, 0, payload.length);
        slots[slot] = new Packet(payload, tag, nonce, aad, redundancyHeader);
        slotSequence[slot] = sequence;
        slotTimestamp[slot] = timestamp;
        if ((short) (sequence - highestSequence) > 0) {
            highestSequence = sequence;
        }

        requestMissing();
        drain();
    }

    private void requestMissing() {
        if (clientControlPort <= 0) {
            return;
        }
        if ((short) (resendSequence - nextSequence) < 0) {
            resendSequence = nextSequence;
        }
        int first = -1;
        int count = 0;
        while ((short) (resendSequence - highestSequence) < 0) {
            int slot = resendSequence % SLOT_COUNT;
            boolean present = slots[slot] != null && slotSequence[slot] == resendSequence;
            if (!present) {
                if (first < 0) first = resendSequence;
                count++;
            } else if (first >= 0) {
                sendResendRequest(first, count);
                first = -1;
                count = 0;
            }
            resendSequence = (resendSequence + 1) & 0xFFFF;
        }
        if (first >= 0) {
            sendResendRequest(first, count);
        }
    }

    private void sendResendRequest(int firstSequence, int count) {
        byte[] request = new byte[8];
        request[0] = (byte) 0x80;
        request[1] = (byte) 0xD5; // RTCP AirPlay retransmit request.
        // AirPlay uses the RTCP length field as a fixed 8-byte request marker.
        // Bytes 2..3 are not a receiver-local sequence number; putting one
        // there makes senders parse the missing range at the wrong offset.
        request[2] = 0;
        request[3] = 2;
        request[4] = (byte) (firstSequence >> 8);
        request[5] = (byte) firstSequence;
        request[6] = (byte) (count >> 8);
        request[7] = (byte) count;
        resendsRequested++;
        try {
            controlSocket.send(new DatagramPacket(request, request.length, clientAddress, clientControlPort));
        } catch (IOException error) {
            ReceiverLog.d(TAG, "Resend request failed: " + error);
        }
    }

    private void drain() {
        while (true) {
            int slot = nextSequence % SLOT_COUNT;
            Packet packet = slots[slot];
            if (packet != null && slotSequence[slot] == nextSequence) {
                slots[slot] = null;
                deliver(packet, slotTimestamp[slot]);
                nextSequence = (nextSequence + 1) & 0xFFFF;
                continue;
            }
            int waiting = (short) (highestSequence - nextSequence);
            if (waiting > reorderWindow) {
                packetsSkipped++;
                nextSequence = (nextSequence + 1) & 0xFFFF;
                continue;
            }
            return;
        }
    }

    private void deliver(Packet packet, long timestamp) {
        byte[] payload = packet.payload;
        // AAC-ELD streams open with 4-byte "no data" markers instead of audio.
        if (payload.length == 4 && payload[0] == 0x00 && payload[1] == 0x68 && payload[2] == 0x34 && payload[3] == 0x00) {
            return;
        }
        try {
            decryptor.decrypt(payload, 0, payload.length, packet.tag, packet.nonce, packet.aad);
        } catch (Exception error) {
            ReceiverLog.e(TAG, "Audio decryption failed", error);
            return;
        }
        if (packet.redundancyHeader != null) {
            int redundantBytes = rfc2198RedundantBytes(packet.redundancyHeader);
            if (redundantBytes < 0 || redundantBytes >= payload.length) {
                return;
            }
            byte[] current = new byte[payload.length - redundantBytes];
            System.arraycopy(payload, redundantBytes, current, 0, current.length);
            payload = current;
        }
        packetsDelivered++;
        long now = System.currentTimeMillis();
        if (now - lastReport > 5000) {
            lastReport = now;
            // Decrypted AAC-ELD frames begin with 0x8c, 0x8d, 0x8e or 0x80-0x82; ALAC frames with 0x20.
            ReceiverLog.i(TAG, "Received " + packetsReceived + ", delivered " + packetsDelivered + ", skipped "
                    + packetsSkipped + ", resend requests " + resendsRequested + ", frame of " + payload.length
                    + " bytes starts " + ReceiverLog.hex(payload, 0, Math.min(8, payload.length)));
        }
        listener.onAudioFrame(payload, timestamp);
    }

    /**
     * Returns the clear RFC 2198 header length. The redundant headers are not
     * encrypted; only the concatenated redundant and primary audio payloads
     * are protected by the selected RTP cipher.
     */
    private static int rfc2198HeaderLength(byte[] packet, int offset, int length) {
        int position = 0;
        while (position < length) {
            int first = packet[offset + position] & 0xff;
            if ((first & 0x80) != 0) {
                if (length - position < 4) {
                    return -1;
                }
                int blockLength = ((packet[offset + position + 2] & 0x03) << 8)
                        | (packet[offset + position + 3] & 0xff);
                if (blockLength == 0) {
                    return -1;
                }
                position += 4;
            } else {
                return position + 1;
            }
        }
        return -1;
    }

    /** Returns the number of older RFC 2198 blocks before the primary frame. */
    private static int rfc2198RedundantBytes(byte[] header) {
        int position = 0;
        int total = 0;
        while (position < header.length) {
            int first = header[position] & 0xff;
            if ((first & 0x80) == 0) {
                return total;
            }
            if (header.length - position < 4) {
                return -1;
            }
            int blockLength = ((header[position + 2] & 0x03) << 8)
                    | (header[position + 3] & 0xff);
            if (blockLength <= 0 || total > Integer.MAX_VALUE - blockLength) {
                return -1;
            }
            total += blockLength;
            position += 4;
        }
        return -1;
    }

    private static final class Packet {
        final byte[] payload;
        final byte[] tag;
        final byte[] nonce;
        final byte[] aad;
        final byte[] redundancyHeader;

        Packet(byte[] payload, byte[] tag, byte[] nonce, byte[] aad, byte[] redundancyHeader) {
            this.payload = payload;
            this.tag = tag;
            this.nonce = nonce;
            this.aad = aad;
            this.redundancyHeader = redundancyHeader;
        }
    }
}
