package org.cosinus.launchertv.airplay.protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * Optional AirPlay 2 gPTP slave for a single RTSP session. Android applications
 * commonly cannot bind UDP 319/320; construction therefore fails cleanly and
 * the caller keeps the RTP 0xD7/NTP timing fallback.
 */
final class PtpTimingReceiver {

    private static final String TAG = "PtpTiming";
    private static final long NANOS_PER_SECOND = 1000000000L;
    private static final int EVENT_PORT = 319;
    private static final int GENERAL_PORT = 320;
    private static final int HEADER_LENGTH = 34;
    private static final int TWO_STEP_FLAG = 0x0200;
    private static final int UNICAST_FLAG = 0x0400;
    private static final int TIMESCALE_FLAG = 0x0008;
    private static final int SIGNALING_TYPE = 0x0C;
    private static final int REQUEST_UNICAST_TLV = 0x0004;
    private static final int GRANT_UNICAST_TLV = 0x0005;
    private static final long UNICAST_REQUEST_DURATION_SECONDS = 60L;
    private static final long SIGNALING_INTERVAL_MILLIS = 30000L;
    /** Delay_Req is a clock probe, not a per-Sync acknowledgement. */
    private static final long DELAY_REQUEST_INTERVAL_NANOS = 1000000000L;
    private static final long DELAY_REQUEST_TIMEOUT_NANOS = 3000000000L;

    private final InetAddress expectedPeer;
    private final long localClockId;
    private final PtpClockMapper mapper;
    private final DatagramSocket eventSocket;
    private final DatagramSocket generalSocket;
    private volatile boolean running;
    private Thread eventThread;
    private Thread generalThread;
    private final Object sampleLock = new Object();
    private volatile long masterClockId;
    /** Source clock identity used by Sync/Follow_Up/Delay_Resp messages. */
    private volatile long masterSourceClockId;
    /** Source port identity announced by the AirPlay sender (clock ID + port). */
    private final byte[] masterPortIdentity = new byte[10];
    private volatile boolean masterPortKnown;
    private int signalingSequence;
    private PendingSync pendingSync;
    private PendingDelay pendingDelay;
    private long lastDelayRequestMonoNanos;

    /*
     * PTP timestamps use an epoch based clock while the media pipeline uses
     * System.nanoTime().  Keep one epoch/monotonic anchor for the lifetime of
     * the process so the conversion keeps nanosecond resolution instead of
     * jumping at every millisecond tick of currentTimeMillis().
     */
    private static final long WALL_BASE_MONO_NANOS = System.nanoTime();
    private static final long WALL_BASE_NANOS = wallClockNanosFromMillis(System.currentTimeMillis());

    private static final class ClockSample {
        final long monoNanos;
        final long wallNanos;

        ClockSample(long monoNanos) {
            this.monoNanos = monoNanos;
            this.wallNanos = PtpTimingReceiver.wallClockNanosAt(monoNanos);
        }

        static ClockSample now() {
            return new ClockSample(System.nanoTime());
        }
    }

    private static final class PendingSync {
        final int sequence;
        final long clockId;
        final long localReceiveMonoNanos;
        final long localReceiveWallNanos;
        final long correctionNanos;

        PendingSync(int sequence, long clockId, long localReceiveMonoNanos,
                long localReceiveWallNanos, long correctionNanos) {
            this.sequence = sequence;
            this.clockId = clockId;
            this.localReceiveMonoNanos = localReceiveMonoNanos;
            this.localReceiveWallNanos = localReceiveWallNanos;
            this.correctionNanos = correctionNanos;
        }
    }

    private static final class PendingDelay {
        final int sequence;
        final long clockId;
        final long remoteSyncNanos;
        final long localSyncReceiveMonoNanos;
        final long localSyncReceiveWallNanos;
        final long localDelaySendMonoNanos;
        final long localDelaySendWallNanos;

        PendingDelay(int sequence, long clockId, long remoteSyncNanos,
                long localSyncReceiveMonoNanos, long localSyncReceiveWallNanos,
                long localDelaySendMonoNanos, long localDelaySendWallNanos) {
            this.sequence = sequence;
            this.clockId = clockId;
            this.remoteSyncNanos = remoteSyncNanos;
            this.localSyncReceiveMonoNanos = localSyncReceiveMonoNanos;
            this.localSyncReceiveWallNanos = localSyncReceiveWallNanos;
            this.localDelaySendMonoNanos = localDelaySendMonoNanos;
            this.localDelaySendWallNanos = localDelaySendWallNanos;
        }
    }

    PtpTimingReceiver(InetAddress expectedPeer, long localClockId, PtpClockMapper mapper)
            throws IOException {
        this.expectedPeer = expectedPeer;
        this.localClockId = localClockId;
        this.mapper = mapper;
        DatagramSocket event = null;
        DatagramSocket general = null;
        try {
            event = bind(EVENT_PORT);
            general = bind(GENERAL_PORT);
            eventSocket = event;
            generalSocket = general;
        } catch (IOException error) {
            if (event != null) event.close();
            if (general != null) general.close();
            throw error;
        }
    }

    void start() {
        running = true;
        eventThread = new Thread(new Runnable() {
            @Override
            public void run() {
                receiveEvent();
            }
        }, "AirPlayPtpEvent");
        generalThread = new Thread(new Runnable() {
            @Override
            public void run() {
                receiveGeneral();
            }
        }, "AirPlayPtpGeneral");
        eventThread.start();
        generalThread.start();
        sendUnicastRequests();
        ReceiverLog.i(TAG, "AirPlay 2 gPTP listening on UDP 319/320");
    }

    void stop() {
        running = false;
        eventSocket.close();
        generalSocket.close();
        if (eventThread != null) eventThread.interrupt();
        if (generalThread != null) generalThread.interrupt();
        synchronized (sampleLock) {
            pendingSync = null;
            pendingDelay = null;
            lastDelayRequestMonoNanos = 0L;
        }
    }

    private DatagramSocket bind(int port) throws IOException {
        DatagramSocket socket = new DatagramSocket(null);
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(port));
        socket.setSoTimeout(1000);
        return socket;
    }

    private void receiveEvent() {
        byte[] buffer = new byte[256];
        while (running) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                eventSocket.receive(packet);
            } catch (java.net.SocketTimeoutException timeout) {
                continue;
            } catch (IOException error) {
                if (running) ReceiverLog.w(TAG, "PTP event receive failed", error);
                continue;
            }
            if (!isPeer(packet) || packet.getLength() < HEADER_LENGTH) continue;
            int type = buffer[0] & 0x0F;
            int length = unsignedShort(buffer, 2);
            if (length < HEADER_LENGTH || length > packet.getLength()) continue;
            if (type == 2 && length >= HEADER_LENGTH + 10) {
                // Some gPTP senders probe peer delay before accepting the timing
                // relationship. Answer the probe even though media scheduling uses
                // the sender's Sync/Follow_Up clock samples below.
                sendPdelayResponse(buffer, packet.getAddress(), ClockSample.now());
                continue;
            }
            if (type != 0) continue;
            int sequence = unsignedShort(buffer, 30);
            long clockId = readLong(buffer, 20);
            long expectedClockId = masterSourceClockId != 0 ? masterSourceClockId : masterClockId;
            if (expectedClockId != 0 && expectedClockId != clockId) continue;
            ClockSample receive = ClockSample.now();
            long correction = correctionNanos(buffer);
            boolean twoStep = (unsignedShort(buffer, 6) & TWO_STEP_FLAG) != 0;
            if (twoStep) {
                synchronized (sampleLock) {
                    pendingSync = new PendingSync(sequence, clockId, receive.monoNanos,
                            receive.wallNanos, correction);
                }
            } else if (length >= 44) {
                long remoteTime = readTimestamp(buffer, 34) + correction;
                mapper.observeOffset(clockId, receive.wallNanos - remoteTime, receive.monoNanos);
            }
        }
    }

    private void receiveGeneral() {
        byte[] buffer = new byte[512];
        long nextSignaling = System.currentTimeMillis() + SIGNALING_INTERVAL_MILLIS;
        while (running) {
            if (System.currentTimeMillis() >= nextSignaling) {
                sendUnicastRequests();
                nextSignaling = System.currentTimeMillis() + SIGNALING_INTERVAL_MILLIS;
            }
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                generalSocket.receive(packet);
            } catch (java.net.SocketTimeoutException timeout) {
                continue;
            } catch (IOException error) {
                if (running) ReceiverLog.w(TAG, "PTP general receive failed", error);
                continue;
            }
            if (!isPeer(packet) || packet.getLength() < HEADER_LENGTH) continue;
            int length = unsignedShort(buffer, 2);
            if (length < HEADER_LENGTH || length > packet.getLength()) continue;
            int type = buffer[0] & 0x0F;
            if (type == 0x0B && length >= 61) {
                masterClockId = readLong(buffer, 53);
                masterSourceClockId = readLong(buffer, 20);
                synchronized (masterPortIdentity) {
                    System.arraycopy(buffer, 20, masterPortIdentity, 0, masterPortIdentity.length);
                    masterPortKnown = true;
                }
            } else if (type == 8 && length >= 44) {
                receiveFollowUp(buffer);
            } else if (type == 9 && length >= 54) {
                receiveDelayResponse(buffer);
            } else if (type == SIGNALING_TYPE) {
                receiveSignaling(buffer, length);
            }
        }
    }

    /** Requests the sender's PTP clock to send the session timing unicast. */
    private synchronized void sendUnicastRequests() {
        if (!running || expectedPeer == null) {
            return;
        }
        final int tlvCount = 3;
        final int packetLength = HEADER_LENGTH + 10 + tlvCount * 10;
        byte[] packet = new byte[packetLength];
        packet[0] = (byte) (0x10 | SIGNALING_TYPE);
        packet[1] = 0x02;
        writeUnsignedShort(packet, 2, packetLength);
        writeUnsignedShort(packet, 6, UNICAST_FLAG | TIMESCALE_FLAG);
        writeLong(packet, 20, localClockId);
        packet[28] = (byte) 0x80;
        packet[29] = 0x01;
        writeUnsignedShort(packet, 30, signalingSequence++ & 0xFFFF);
        packet[32] = 0x05;
        packet[33] = (byte) 0x7F;
        // Before the first Announce we use the wildcard identity. Once the sender
        // has announced its PTP port, target that exact port for stricter peers.
        synchronized (masterPortIdentity) {
            if (masterPortKnown) {
                System.arraycopy(masterPortIdentity, 0, packet, HEADER_LENGTH,
                        masterPortIdentity.length);
            }
        }
        int offset = HEADER_LENGTH + 10;
        writeUnicastRequestTlv(packet, offset, 0xB0, 0);       // Announce
        writeUnicastRequestTlv(packet, offset + 10, 0x00, -3); // Sync
        writeUnicastRequestTlv(packet, offset + 20, 0x90, 0); // Delay_Resp
        try {
            generalSocket.send(new DatagramPacket(packet, packet.length, expectedPeer, GENERAL_PORT));
            ReceiverLog.d(TAG, "AirPlay gPTP requested unicast Announce/Sync/Delay_Resp");
        } catch (IOException error) {
            if (running) ReceiverLog.d(TAG, "PTP unicast request failed");
        }
    }

    private static void writeUnicastRequestTlv(byte[] packet, int offset, int messageType,
            int logInterval) {
        writeUnsignedShort(packet, offset, REQUEST_UNICAST_TLV);
        writeUnsignedShort(packet, offset + 2, 6);
        packet[offset + 4] = (byte) messageType;
        packet[offset + 5] = (byte) logInterval;
        writeUnsignedInt(packet, offset + 6, UNICAST_REQUEST_DURATION_SECONDS);
    }

    /** Logs unicast grants; the sender's subsequent packets are handled normally. */
    private void receiveSignaling(byte[] packet, int length) {
        int offset = HEADER_LENGTH + 10;
        boolean granted = false;
        while (offset + 4 <= length) {
            int type = unsignedShort(packet, offset);
            int tlvLength = unsignedShort(packet, offset + 2);
            if (tlvLength < 0 || offset + 4 + tlvLength > length) {
                return;
            }
            if (type == GRANT_UNICAST_TLV && tlvLength >= 8) {
                granted = true;
            }
            offset += 4 + tlvLength;
        }
        if (granted) {
            ReceiverLog.d(TAG, "AirPlay gPTP unicast timing grant received");
        }
    }

    /** Answers a two-step gPTP Pdelay_Req from the active AirPlay sender. */
    private void sendPdelayResponse(byte[] request, InetAddress address, ClockSample receive) {
        int sequence = unsignedShort(request, 30);
        int length = HEADER_LENGTH + 20;
        byte[] response = new byte[length];
        writePtpHeader(response, 3, length, UNICAST_FLAG | TIMESCALE_FLAG | TWO_STEP_FLAG,
                sequence, 0x00, -3);
        writeTimestamp(response, HEADER_LENGTH, receive.wallNanos);
        System.arraycopy(request, 20, response, HEADER_LENGTH + 10, 10);
        try {
            eventSocket.send(new DatagramPacket(response, response.length, address, EVENT_PORT));

            ClockSample followUp = ClockSample.now();
            byte[] follow = new byte[length];
            writePtpHeader(follow, 0x0A, length, UNICAST_FLAG | TIMESCALE_FLAG,
                    sequence, 0x00, -3);
            writeTimestamp(follow, HEADER_LENGTH, followUp.wallNanos);
            System.arraycopy(request, 20, follow, HEADER_LENGTH + 10, 10);
            generalSocket.send(new DatagramPacket(follow, follow.length, address, GENERAL_PORT));
        } catch (IOException error) {
            if (running) ReceiverLog.d(TAG, "PTP Pdelay response failed");
        }
    }

    private void writePtpHeader(byte[] packet, int type, int length, int flags,
            int sequence, int control, int logInterval) {
        packet[0] = (byte) (0x10 | (type & 0x0F));
        packet[1] = 0x02;
        writeUnsignedShort(packet, 2, length);
        writeUnsignedShort(packet, 6, flags);
        writeLong(packet, 20, localClockId);
        packet[28] = (byte) 0x80;
        packet[29] = 0x01;
        writeUnsignedShort(packet, 30, sequence);
        packet[32] = (byte) control;
        packet[33] = (byte) logInterval;
    }

    private void receiveFollowUp(byte[] packet) {
        int sequence = unsignedShort(packet, 30);
        long packetClockId = readLong(packet, 20);
        PendingSync sync;
        synchronized (sampleLock) {
            sync = pendingSync != null && pendingSync.sequence == sequence
                    && pendingSync.clockId == packetClockId ? pendingSync : null;
            pendingSync = null;
        }
        if (sync == null) return;
        long remoteTime = readTimestamp(packet, 34) + sync.correctionNanos
                + correctionNanos(packet);
        // Keep a useful one-way mapping for every Follow_Up. A Delay_Req is
        // deliberately throttled: the sender's Sync cadence can be 8 Hz while
        // standard PTP delay probes are roughly 1 Hz.
        mapper.observeOffset(sync.clockId,
                sync.localReceiveWallNanos - remoteTime, sync.localReceiveMonoNanos);
        ClockSample delaySend = ClockSample.now();
        boolean requestDelay = false;
        synchronized (sampleLock) {
            if (pendingDelay != null
                    && delaySend.monoNanos - pendingDelay.localDelaySendMonoNanos
                    >= DELAY_REQUEST_TIMEOUT_NANOS) {
                pendingDelay = null;
            }
            if (pendingDelay == null
                    && (lastDelayRequestMonoNanos == 0L
                    || delaySend.monoNanos - lastDelayRequestMonoNanos
                    >= DELAY_REQUEST_INTERVAL_NANOS)) {
                pendingDelay = new PendingDelay(sequence, sync.clockId, remoteTime,
                        sync.localReceiveMonoNanos, sync.localReceiveWallNanos,
                        delaySend.monoNanos, delaySend.wallNanos);
                lastDelayRequestMonoNanos = delaySend.monoNanos;
                requestDelay = true;
            }
        }
        if (requestDelay) {
            sendDelayRequest(sequence, delaySend.wallNanos);
        }
    }

    private void receiveDelayResponse(byte[] packet) {
        int sequence = unsignedShort(packet, 30);
        PendingDelay delay;
        synchronized (sampleLock) {
            delay = pendingDelay != null && pendingDelay.sequence == sequence ? pendingDelay : null;
        }
        if (delay == null) return;
        if (readLong(packet, 20) != delay.clockId) {
            return;
        }
        if (readLong(packet, 44) != localClockId) {
            return;
        }
        synchronized (sampleLock) {
            if (pendingDelay != delay) {
                return;
            }
            pendingDelay = null;
        }
        long remoteReceive = readTimestamp(packet, 34) + correctionNanos(packet);
        ClockSample receive = ClockSample.now();
        long ptpOffset = ((delay.localSyncReceiveWallNanos - delay.remoteSyncNanos)
                + (delay.localDelaySendWallNanos - remoteReceive)) / 2L;
        long localClockOffset = ((delay.localSyncReceiveMonoNanos
                - delay.localSyncReceiveWallNanos)
                + (delay.localDelaySendMonoNanos - delay.localDelaySendWallNanos)) / 2L;
        mapper.observeOffset(delay.clockId, localClockOffset + ptpOffset, receive.monoNanos);
    }

    private void sendDelayRequest(int sequence, long localWallNanos) {
        byte[] packet = new byte[44];
        packet[0] = 0x11;
        packet[1] = 0x02;
        writeUnsignedShort(packet, 2, packet.length);
        writeUnsignedShort(packet, 6, UNICAST_FLAG);
        writeLong(packet, 20, localClockId);
        packet[28] = (byte) 0x80;
        packet[29] = 0x01;
        writeUnsignedShort(packet, 30, sequence);
        packet[32] = 0x01;
        packet[33] = (byte) 0x7F;
        writeTimestamp(packet, 34, localWallNanos);
        try {
            eventSocket.send(new DatagramPacket(packet, packet.length, expectedPeer, EVENT_PORT));
        } catch (IOException error) {
            if (running) ReceiverLog.d(TAG, "PTP Delay_Req failed");
        }
    }

    private boolean isPeer(DatagramPacket packet) {
        return expectedPeer == null || expectedPeer.equals(packet.getAddress());
    }

    private static int unsignedShort(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    private static long correctionNanos(byte[] data) {
        // PTP correctionField is a signed 64-bit value in 2^-16 nanoseconds.
        // Treating it as unsigned turns a negative correction into a huge positive
        // offset and makes the subsequent SETRATEANCHORTIME mapping unusable.
        long scaled = readSignedLong(data, 8);
        return scaled / 65536L;
    }

    private static long readTimestamp(byte[] data, int offset) {
        long seconds = 0;
        for (int i = 0; i < 6; i++) {
            seconds = (seconds << 8) | (data[offset + i] & 0xFFL);
        }
        long fraction = ((data[offset + 6] & 0xFFL) << 24)
                | ((data[offset + 7] & 0xFFL) << 16)
                | ((data[offset + 8] & 0xFFL) << 8)
                | (data[offset + 9] & 0xFFL);
        long nanos = (fraction * NANOS_PER_SECOND) >>> 32;
        return seconds * NANOS_PER_SECOND + nanos;
    }

    private static long wallClockNanosAt(long monoNanos) {
        return WALL_BASE_NANOS + (monoNanos - WALL_BASE_MONO_NANOS);
    }

    /** Converts Unix milliseconds without overflowing long before the nanosecond conversion. */
    private static long wallClockNanosFromMillis(long millis) {
        long seconds = millis / 1000L;
        long remainderMillis = millis % 1000L;
        return seconds * NANOS_PER_SECOND + remainderMillis * 1000000L;
    }

    private static void writeTimestamp(byte[] data, int offset, long nanos) {
        long seconds = nanos / 1000000000L;
        long fraction = ((nanos % NANOS_PER_SECOND) << 32) / NANOS_PER_SECOND;
        for (int i = 5; i >= 0; i--) {
            data[offset + i] = (byte) seconds;
            seconds >>>= 8;
        }
        data[offset + 6] = (byte) (fraction >>> 24);
        data[offset + 7] = (byte) (fraction >>> 16);
        data[offset + 8] = (byte) (fraction >>> 8);
        data[offset + 9] = (byte) fraction;
    }

    private static long readLong(byte[] data, int offset) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (data[offset + i] & 0xFFL);
        }
        return value;
    }

    private static long readSignedLong(byte[] data, int offset) {
        return readLong(data, offset);
    }

    private static void writeUnsignedShort(byte[] data, int offset, int value) {
        data[offset] = (byte) (value >>> 8);
        data[offset + 1] = (byte) value;
    }

    private static void writeUnsignedInt(byte[] data, int offset, long value) {
        data[offset] = (byte) (value >>> 24);
        data[offset + 1] = (byte) (value >>> 16);
        data[offset + 2] = (byte) (value >>> 8);
        data[offset + 3] = (byte) value;
    }

    private static void writeLong(byte[] data, int offset, long value) {
        for (int i = 7; i >= 0; i--) {
            data[offset + i] = (byte) value;
            value >>>= 8;
        }
    }
}
