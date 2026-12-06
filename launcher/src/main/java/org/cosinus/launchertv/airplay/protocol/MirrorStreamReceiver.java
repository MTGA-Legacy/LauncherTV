package org.cosinus.launchertv.airplay.protocol;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Arrays;

/**
 * Receives the screen mirroring stream: a TCP connection carrying 128-byte headers, each followed
 * by a payload. Type 0 payloads are either HAP ChaCha20-Poly1305 or legacy AES-CTR encrypted
 * H.264 access units with 4-byte length prefixes; type 1 payloads carry the SPS and PPS in clear.
 */
final class MirrorStreamReceiver {

    private static final String TAG = "Mirror";
    private static final int HEADER_SIZE = 128;
    private static final int MAXIMUM_PAYLOAD = 8 * 1024 * 1024;

    private final ServerSocket serverSocket;
    private final MediaKeys.MirrorDecryptor decryptor;
    private final ReceiverListener listener;
    private final InetAddress expectedPeer;
    private Thread thread;
    private volatile boolean running;
    private volatile Socket connection;

    private long framesReceived;
    private long bytesReceived;
    private byte[] sequenceParameterSet;
    private byte[] pictureParameterSet;
    private int videoWidth;
    private int videoHeight;

    MirrorStreamReceiver(MediaKeys.MirrorDecryptor decryptor, ReceiverListener listener,
            InetAddress expectedPeer) throws IOException {
        this.decryptor = decryptor;
        this.listener = listener;
        this.expectedPeer = expectedPeer;
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(0));
    }

    int localPort() {
        return serverSocket.getLocalPort();
    }

    void start() {
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    receive();
                } catch (Exception error) {
                    if (running) {
                        ReceiverLog.w(TAG, "Mirroring stream ended: " + error);
                    }
                } finally {
                    ReceiverLog.i(TAG, "Mirroring stream closed after " + framesReceived + " frames, "
                            + (bytesReceived / 1024) + " KiB");
                    closeQuietly();
                }
            }
        }, "MirrorStreamReceiver");
        thread.setPriority(Thread.MAX_PRIORITY - 1);
        thread.start();
    }

    void stop() {
        running = false;
        closeQuietly();
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void closeQuietly() {
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
        Socket current = connection;
        if (current != null) {
            try {
                current.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void receive() throws Exception {
        while (running) {
            Socket socket = serverSocket.accept();
            if (expectedPeer != null && !expectedPeer.equals(socket.getInetAddress())) {
                ReceiverLog.w(TAG, "Rejecting mirroring connection from "
                        + socket.getInetAddress().getHostAddress());
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // A rejected peer must not terminate the listener for the valid sender.
                }
                continue;
            }
            Socket previous = connection;
            connection = socket;
            if (previous != null && previous != socket) {
                try {
                    previous.close();
                } catch (IOException ignored) {
                }
            }
            socket.setTcpNoDelay(true);
            socket.setReceiveBufferSize(1024 * 1024);
            ReceiverLog.i(TAG, "Mirroring connection from " + socket.getInetAddress().getHostAddress());
            final Socket accepted = socket;
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        receiveConnection(accepted);
                    } catch (Exception error) {
                        if (running && connection == accepted) {
                            ReceiverLog.w(TAG, "Mirroring connection ended: " + error);
                        }
                    } finally {
                        if (connection == accepted) {
                            connection = null;
                        }
                        try {
                            accepted.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
            }, "MirrorStreamData");
            reader.setPriority(Thread.MAX_PRIORITY - 1);
            reader.start();
        }
    }

    private void receiveConnection(Socket socket) throws Exception {
        // The sender starts a fresh encrypted stream after a TCP reconnect;
        // HAP frame counters are per stream, not per SETUP session.
        decryptor.reset();
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(socket.getInputStream(), 256 * 1024));
        byte[] header = new byte[HEADER_SIZE];
        long lastReport = System.currentTimeMillis();

        while (running && connection == socket) {
            try {
                in.readFully(header);
            } catch (EOFException | SocketException end) {
                return;
            }
            int payloadSize = readIntLittleEndian(header, 0);
            int payloadType = header[4] & 0xFF;
            int payloadOption = header[6] & 0xFF;
            if (payloadSize < 0 || payloadSize > MAXIMUM_PAYLOAD) {
                throw new IOException("Invalid mirroring payload size " + payloadSize);
            }
            byte[] payload = new byte[payloadSize];
            in.readFully(payload);
            if (!running || connection != socket) {
                return;
            }
            bytesReceived += HEADER_SIZE + payloadSize;

            switch (payloadType) {
                case 0x00:
                    int videoLength = decryptor.decrypt(header, payload);
                    handleVideo(payload, videoLength, readLongLittleEndian(header, 8));
                    break;
                case 0x01:
                    handleParameterSets(header, payload, payloadOption);
                    break;
                default:
                    // 0x02 heartbeat and 0x05 streaming statistics: nothing to do.
                    break;
            }

            long now = System.currentTimeMillis();
            if (now - lastReport > 10000) {
                ReceiverLog.d(TAG, "Received " + framesReceived + " frames, " + (bytesReceived / 1024) + " KiB");
                lastReport = now;
            }
        }
    }

    private void handleVideo(byte[] payload, int payloadLength, long timestamp) {
        // Replace each AVCC length with an Annex B start code. Apple can repeat
        // AUD/SPS/PPS in-band; the decoder already has them in csd-0/csd-1, so
        // filter those NALs and refresh the parameters only when they change.
        boolean keyFrame = false;
        int position = 0;
        byte[] inBandSps = null;
        byte[] inBandPps = null;
        ByteArrayOutputStream annexB = new ByteArrayOutputStream(payloadLength);
        while (position + 4 <= payloadLength) {
            int nalLength = ((payload[position] & 0xFF) << 24) | ((payload[position + 1] & 0xFF) << 16)
                    | ((payload[position + 2] & 0xFF) << 8) | (payload[position + 3] & 0xFF);
            if (nalLength <= 0 || nalLength > payloadLength - position - 4) {
                ReceiverLog.w(TAG, "Dropping frame with invalid NAL length " + nalLength
                        + " at " + position + " of " + payloadLength + " (decryption out of step?)");
                return;
            }
            int nalType = payload[position + 4] & 0x1F;
            int nalStart = position + 4;
            if (nalType == 7) {
                inBandSps = copyBytes(payload, nalStart, nalLength);
            } else if (nalType == 8) {
                inBandPps = copyBytes(payload, nalStart, nalLength);
            } else if (nalType != 9) {
                annexB.write(0);
                annexB.write(0);
                annexB.write(0);
                annexB.write(1);
                annexB.write(payload, nalStart, nalLength);
                if (nalType == 5) {
                    keyFrame = true;
                }
            }
            position += 4 + nalLength;
        }
        if (position != payloadLength) {
            ReceiverLog.w(TAG, "Dropping frame with trailing " + (payloadLength - position)
                    + " bytes after NAL units");
            return;
        }
        if (inBandSps != null || inBandPps != null) {
            byte[] nextSps = inBandSps == null ? sequenceParameterSet : inBandSps;
            byte[] nextPps = inBandPps == null ? pictureParameterSet : inBandPps;
            if (nextSps != null && nextPps != null
                    && (!Arrays.equals(sequenceParameterSet, nextSps)
                    || !Arrays.equals(pictureParameterSet, nextPps))) {
                sequenceParameterSet = nextSps;
                pictureParameterSet = nextPps;
                listener.onVideoParameters(nextSps, nextPps, videoWidth, videoHeight);
            }
        }
        byte[] frame = annexB.toByteArray();
        if (frame.length == 0) {
            return;
        }
        framesReceived++;
        listener.onVideoFrame(frame, TimingClient.ntpToNanoseconds(timestamp), keyFrame);
    }

    private static byte[] copyBytes(byte[] data, int offset, int length) {
        byte[] copy = new byte[length];
        System.arraycopy(data, offset, copy, 0, length);
        return copy;
    }

    private void handleParameterSets(byte[] header, byte[] payload, int payloadOption) {
        byte[] configuration = stripAvcConfigurationFourCc(payload);
        if (configuration.length < 11) {
            ReceiverLog.d(TAG, "Parameter packet without payload, option 0x" + Integer.toHexString(payloadOption));
            return;
        }
        if ((configuration[0] & 0xFF) != 1 || (configuration[5] & 0x1F) < 1) {
            ReceiverLog.w(TAG, "Unsupported AVC configuration record");
            return;
        }
        // avcC layout: version, profile, compatibility, level, length size, SPS count,
        // then one or more length-prefixed SPS records followed by PPS records.
        int offset = 6;
        int spsCount = configuration[5] & 0x1F;
        byte[] sps = null;
        for (int index = 0; index < spsCount; index++) {
            if (offset + 2 > configuration.length) {
                ReceiverLog.w(TAG, "Malformed SPS/PPS packet");
                return;
            }
            int length = ((configuration[offset] & 0xFF) << 8) | (configuration[offset + 1] & 0xFF);
            offset += 2;
            if (length <= 0 || offset + length > configuration.length) {
                ReceiverLog.w(TAG, "Malformed SPS in parameter packet");
                return;
            }
            if (sps == null) {
                sps = copyBytes(configuration, offset, length);
            }
            offset += length;
        }
        if (sps == null || offset >= configuration.length) {
            ReceiverLog.w(TAG, "AVC configuration has no SPS/PPS");
            return;
        }
        int ppsCount = configuration[offset++] & 0xFF;
        if (ppsCount < 1) {
            ReceiverLog.w(TAG, "AVC configuration has no PPS");
            return;
        }
        byte[] pps = null;
        for (int index = 0; index < ppsCount; index++) {
            if (offset + 2 > configuration.length) {
                ReceiverLog.w(TAG, "Malformed PPS in parameter packet");
                return;
            }
            int length = ((configuration[offset] & 0xFF) << 8) | (configuration[offset + 1] & 0xFF);
            offset += 2;
            if (length <= 0 || offset + length > configuration.length) {
                ReceiverLog.w(TAG, "Malformed PPS in parameter packet");
                return;
            }
            if (pps == null) {
                pps = copyBytes(configuration, offset, length);
            }
            offset += length;
        }
        int recordEnd = offset;
        if (configuration.length > recordEnd) {
            int remaining = configuration.length - recordEnd;
            boolean appleTrailer = remaining == 4
                    && configuration[recordEnd] == 0x02
                    && configuration[recordEnd + 1] == 0x00
                    && configuration[recordEnd + 2] == 0x00
                    && configuration[recordEnd + 3] == 0x00;
            if (!appleTrailer) {
                ReceiverLog.w(TAG, "Ignoring " + remaining + " unexpected AVC configuration bytes");
            }
        }

        int width = (int) Float.intBitsToFloat(readIntLittleEndian(header, 56));
        int height = (int) Float.intBitsToFloat(readIntLittleEndian(header, 60));
        int sourceWidth = (int) Float.intBitsToFloat(readIntLittleEndian(header, 40));
        int sourceHeight = (int) Float.intBitsToFloat(readIntLittleEndian(header, 44));
        ReceiverLog.i(TAG, "H.264 profile " + (configuration[1] & 0xFF) + " level " + (configuration[3] & 0xFF)
                + ", picture " + width + "x" + height + ", source " + sourceWidth + "x" + sourceHeight
                + ", option 0x" + Integer.toHexString(payloadOption));
        sequenceParameterSet = sps;
        pictureParameterSet = pps;
        videoWidth = width;
        videoHeight = height;
        listener.onVideoParameters(sps, pps, width, height);
    }

    /** Modern HAP screen packets prefix the avcC record with a four-character codec marker. */
    private static byte[] stripAvcConfigurationFourCc(byte[] payload) {
        for (int offset = 0; offset + 8 <= payload.length && offset < 32; offset++) {
            if (payload[offset] == 'a' && payload[offset + 1] == 'v'
                    && payload[offset + 2] == 'c' && payload[offset + 3] == 'C') {
                return copyBytes(payload, offset + 4, payload.length - offset - 4);
            }
        }
        return payload;
    }

    private static int readIntLittleEndian(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16) | ((data[offset + 3] & 0xFF) << 24);
    }

    private static long readLongLittleEndian(byte[] data, int offset) {
        return (readIntLittleEndian(data, offset) & 0xFFFFFFFFL)
                | ((long) readIntLittleEndian(data, offset + 4) << 32);
    }
}
