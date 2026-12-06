package org.cosinus.launchertv.airplay.protocol;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/** Receives AirPlay 2 buffered (type 103) audio packets over a framed TCP stream. */
final class BufferedAudioStreamReceiver {

    private static final String TAG = "BufferedAudio";
    private static final int MAXIMUM_PACKET = 128 * 1024;

    private final MediaKeys.AudioDecryptor decryptor;
    private final ReceiverListener listener;
    private final InetAddress expectedPeer;
    private final PtpClockMapper ptpClockMapper;
    private final ServerSocket dataServer;
    private final DatagramSocket controlSocket;
    private Thread thread;
    private Thread dataReaderThread;
    private Thread controlThread;
    private volatile boolean running;
    private volatile Socket dataSocket;
    private volatile int discardThroughSequence = -1;
    private volatile long discardThroughTimestamp = -1;
    /** Buffered audio has its own clock handshake, independent of RTP retransmits. */
    private long anchorRtpTimestamp = -1;
    private long anchorNetworkTimeSeconds = -1;
    private long anchorNetworkTimeFraction;
    private long anchorNetworkTimeTimelineId;
    private int anchorRate;
    private long lastRtpTimestamp = -1;
    private long packetsReceived;

    BufferedAudioStreamReceiver(MediaKeys.AudioDecryptor decryptor, ReceiverListener listener,
            InetAddress expectedPeer, PtpClockMapper ptpClockMapper) throws IOException {
        this.decryptor = decryptor;
        this.listener = listener;
        this.expectedPeer = expectedPeer;
        this.ptpClockMapper = ptpClockMapper;
        dataServer = new ServerSocket();
        dataServer.setReuseAddress(true);
        dataServer.bind(new InetSocketAddress(0));
        controlSocket = new DatagramSocket(new InetSocketAddress(0));
        controlSocket.setSoTimeout(1000);
    }

    int dataPort() {
        return dataServer.getLocalPort();
    }

    int controlPort() {
        return controlSocket.getLocalPort();
    }

    long streamId() {
        return System.currentTimeMillis() & 0xffffffffL;
    }

    void start() {
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                receive();
            }
        }, "AirPlayBufferedAudio");
        thread.start();
        controlThread = new Thread(new Runnable() {
            @Override
            public void run() {
                receiveControl();
            }
        }, "AirPlayBufferedAudioControl");
        controlThread.start();
    }

    void stop() {
        running = false;
        try {
            dataServer.close();
        } catch (IOException ignored) {
        }
        controlSocket.close();
        Socket socket = dataSocket;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
        if (dataReaderThread != null) {
            dataReaderThread.interrupt();
            dataReaderThread = null;
        }
        if (controlThread != null) {
            controlThread.interrupt();
            controlThread = null;
        }
    }

    /**
     * Discards buffered RTP frames through the sequence requested by FLUSHBUFFERED.
     * Buffered AirPlay uses the low 23 bits of bytes 1..3 as its wire sequence;
     * byte 1 still carries the RTP marker bit in its high bit.
     */
    void flush() {
        discardThroughSequence = -1;
        discardThroughTimestamp = -1;
        clearAnchor();
        ReceiverLog.d(TAG, "Buffered audio flush without sequence boundary");
    }

    void flush(int sequence) {
        discardThroughSequence = sequence & 0x7FFFFF;
        discardThroughTimestamp = -1;
        clearAnchor();
        ReceiverLog.d(TAG, "Buffered audio flush through sequence " + sequence);
    }

    void flushTimestamp(long timestamp) {
        discardThroughSequence = -1;
        discardThroughTimestamp = timestamp & 0xFFFFFFFFL;
        clearAnchor();
        ReceiverLog.d(TAG, "Buffered audio flush through timestamp " + discardThroughTimestamp);
    }

    /** Starts or pauses the buffered timeline and returns the receiver's current anchor. */
    synchronized Map<String, Object> setRate(long rtpTimestamp, int rate) {
        long timestamp = rtpTimestamp >= 0 ? rtpTimestamp & 0xFFFFFFFFL : lastRtpTimestamp;
        if (timestamp < 0) {
            return null;
        }
        anchorRtpTimestamp = timestamp;
        anchorRate = rate == 0 ? 0 : 1;
        if (anchorNetworkTimeSeconds < 0) {
            useCurrentNetworkTime();
        }
        return anchor();
    }

    /** Applies a sender supplied PTP/NTP anchor for SETRATEANCHORTIME. */
    synchronized Map<String, Object> setRateAnchor(long rtpTimestamp, long networkTimeSeconds,
            long networkTimeFraction, long timelineId, int rate) {
        anchorRtpTimestamp = rtpTimestamp & 0xFFFFFFFFL;
        anchorNetworkTimeSeconds = networkTimeSeconds;
        anchorNetworkTimeFraction = networkTimeFraction;
        anchorNetworkTimeTimelineId = timelineId;
        anchorRate = rate == 0 ? 0 : 1;
        return anchor();
    }

    /** Answers GETANCHOR with the last buffered timeline position. */
    synchronized Map<String, Object> anchor() {
        if (anchorRtpTimestamp < 0 || anchorNetworkTimeSeconds < 0) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rtpTime", anchorRtpTimestamp);
        result.put("networkTimeSecs", anchorNetworkTimeSeconds);
        result.put("networkTimeFrac", anchorNetworkTimeFraction);
        result.put("rate", (long) anchorRate);
        if (anchorNetworkTimeTimelineId != 0) {
            result.put("networkTimeTimelineID", anchorNetworkTimeTimelineId);
        }
        return result;
    }

    private synchronized void clearAnchor() {
        anchorRtpTimestamp = -1;
        anchorNetworkTimeSeconds = -1;
        anchorNetworkTimeFraction = 0;
        anchorNetworkTimeTimelineId = 0;
        anchorRate = 0;
    }

    /** Uses Unix epoch seconds plus a 64-bit fractional second, as required by AirPlay anchors. */
    private void useCurrentNetworkTime() {
        long nowMillis = System.currentTimeMillis();
        anchorNetworkTimeSeconds = nowMillis / 1000L;
        long milliseconds = nowMillis % 1000L;
        anchorNetworkTimeFraction = BigInteger.valueOf(milliseconds)
                .shiftLeft(64)
                .divide(BigInteger.valueOf(1000L))
                .longValue();
    }

    private void receive() {
        while (running) {
            try {
                // A sender may close and recreate the buffered stream after a seek,
                // route change, or Wi-Fi handover. Keep the listening socket alive so
                // the same SETUP can recover without restarting the receiver service.
                final Socket socket = dataServer.accept();
                if (expectedPeer != null && !expectedPeer.equals(socket.getInetAddress())) {
                    ReceiverLog.w(TAG, "Rejecting buffered audio connection from "
                            + socket.getInetAddress().getHostAddress());
                    socket.close();
                    continue;
                }
                Socket previous = dataSocket;
                dataSocket = socket;
                if (previous != null && previous != socket) {
                    try {
                        previous.close();
                    } catch (IOException ignored) {
                    }
                }
                dataReaderThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        receiveConnection(socket);
                    }
                }, "AirPlayBufferedAudioData");
                dataReaderThread.start();
            } catch (IOException error) {
                if (running) {
                    ReceiverLog.w(TAG, "Buffered audio receive failed", error);
                }
            }
        }
    }

    private void receiveConnection(Socket socket) {
        try {
            DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            while (running && dataSocket == socket) {
                int high;
                try {
                    high = input.readUnsignedByte();
                } catch (EOFException end) {
                    break;
                }
                int low = input.readUnsignedByte();
                // Buffered AirPlay frames use a two-byte big-endian length
                // prefix. The count includes those two prefix bytes.
                int framedLength = (high << 8) | low;
                int packetLength = framedLength - 2;
                if (packetLength < 12 || packetLength > MAXIMUM_PACKET) {
                    throw new IOException("Invalid buffered RTP frame length " + framedLength);
                }
                byte[] packet = new byte[packetLength];
                input.readFully(packet);
                deliver(packet);
            }
        } catch (IOException error) {
            if (running && dataSocket == socket) {
                ReceiverLog.w(TAG, "Buffered audio receive failed", error);
            }
        } finally {
            if (dataSocket == socket) {
                dataSocket = null;
            }
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Receives the RTCP timing channel shared by realtime and buffered audio. */
    private void receiveControl() {
        byte[] buffer = new byte[256];
        while (running) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                controlSocket.receive(packet);
            } catch (SocketTimeoutException timeout) {
                continue;
            } catch (IOException error) {
                if (running) {
                    ReceiverLog.w(TAG, "Buffered audio control receive failed", error);
                }
                continue;
            }
            if (expectedPeer != null && !expectedPeer.equals(packet.getAddress())) {
                continue;
            }
            int length = packet.getLength();
            if (length < 28 || (buffer[0] & 0xC0) != 0x80 || (buffer[1] & 0xFF) != 0xD7) {
                continue;
            }
            long senderRtpTimestamp = readUnsignedInt(buffer, 4);
            long senderPtpNanos = readLong(buffer, 8);
            long clockIdentity = readLong(buffer, 20);
            long localReceiveNanos = System.nanoTime();
            ptpClockMapper.observe(clockIdentity, senderPtpNanos, localReceiveNanos);
            Long localSyncTime = ptpClockMapper.toLocalMonotonicNanos(clockIdentity,
                    senderPtpNanos / 1000000000L,
                    ((senderPtpNanos % 1000000000L) << 32) / 1000000000L);
            if (localSyncTime != null) {
                listener.onAudioSyncAnchor(senderRtpTimestamp, localSyncTime);
            }
        }
    }

    private void deliver(byte[] packet) {
        RtpPacket rtp = RtpPacket.parse(packet, 0, packet.length);
        if (rtp == null) {
            return;
        }
        if (discardThroughSequence >= 0) {
            // Type 103 uses the low 23 bits of bytes 1..3. The high bit of
            // byte 1 is RTP's marker bit and is not part of the sequence.
            int sequence = bufferedWireSequence(packet);
            int distance = (sequence - discardThroughSequence) & 0x7FFFFF;
            if (distance == 0 || distance > 0x400000) {
                return;
            }
            discardThroughSequence = -1;
        }
        if (discardThroughTimestamp >= 0) {
            long timestamp = rtp.timestamp;
            long distance = (timestamp - discardThroughTimestamp) & 0xFFFFFFFFL;
            if (distance == 0 || distance > 0x80000000L) {
                return;
            }
            discardThroughTimestamp = -1;
        }
        int payloadLength = rtp.payloadLength;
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
            System.arraycopy(packet, 4, aad, 0, aad.length);
            System.arraycopy(packet, rtp.payloadOffset + payloadLength, tag, 0, tag.length);
            System.arraycopy(packet, rtp.payloadOffset + payloadLength + tag.length, nonce, 0, nonce.length);
        }
        byte[] payload = new byte[payloadLength];
        System.arraycopy(packet, rtp.payloadOffset, payload, 0, payload.length);
        try {
            decryptor.decrypt(payload, 0, payload.length, tag, nonce, aad);
            if (payload.length == 4 && payload[0] == 0 && payload[1] == 0x68
                    && payload[2] == 0x34 && payload[3] == 0) {
                return;
            }
            long timestamp = rtp.timestamp;
            lastRtpTimestamp = timestamp;
            packetsReceived++;
            listener.onAudioFrame(payload, timestamp);
        } catch (Exception error) {
            if (packetsReceived < 5 || packetsReceived % 100 == 0) {
                ReceiverLog.w(TAG, "Buffered audio decryption failed", error);
            }
        }
    }

    private static long readUnsignedInt(byte[] data, int offset) {
        return ((data[offset] & 0xffL) << 24) | ((data[offset + 1] & 0xffL) << 16)
                | ((data[offset + 2] & 0xffL) << 8) | (data[offset + 3] & 0xffL);
    }

    /** Returns the AirPlay buffered wire sequence (23 bits, marker excluded). */
    private static int bufferedWireSequence(byte[] packet) {
        return ((packet[1] & 0x7F) << 16)
                | ((packet[2] & 0xFF) << 8)
                | (packet[3] & 0xFF);
    }

    private static long readLong(byte[] data, int offset) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (data[offset + i] & 0xffL);
        }
        return value;
    }
}
