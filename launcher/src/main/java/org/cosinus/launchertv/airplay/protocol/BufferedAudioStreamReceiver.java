package org.cosinus.launchertv.airplay.protocol;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Receives AirPlay 2 buffered (type 103) audio packets over a framed TCP stream. */
final class BufferedAudioStreamReceiver {

    private static final String TAG = "BufferedAudio";
    private static final int MAXIMUM_PACKET = 128 * 1024;

    private final MediaKeys.AudioDecryptor decryptor;
    private final ReceiverListener listener;
    private final ServerSocket dataServer;
    private final DatagramSocket controlSocket;
    private Thread thread;
    private Thread dataReaderThread;
    private volatile boolean running;
    private volatile Socket dataSocket;
    private volatile int discardThroughSequence = -1;
    private volatile long discardThroughTimestamp = -1;
    private long packetsReceived;

    BufferedAudioStreamReceiver(MediaKeys.AudioDecryptor decryptor, ReceiverListener listener) throws IOException {
        this.decryptor = decryptor;
        this.listener = listener;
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
    }

    /** Discards buffered RTP frames through the sequence requested by FLUSHBUFFERED. */
    void flush() {
        discardThroughSequence = -1;
        discardThroughTimestamp = -1;
        ReceiverLog.d(TAG, "Buffered audio flush without sequence boundary");
    }

    void flush(int sequence) {
        discardThroughSequence = sequence & 0x7FFFFF;
        discardThroughTimestamp = -1;
        ReceiverLog.d(TAG, "Buffered audio flush through sequence " + sequence);
    }

    void flushTimestamp(long timestamp) {
        discardThroughSequence = -1;
        discardThroughTimestamp = timestamp & 0xFFFFFFFFL;
        ReceiverLog.d(TAG, "Buffered audio flush through timestamp " + discardThroughTimestamp);
    }

    private void receive() {
        while (running) {
            try {
                // A sender may close and recreate the buffered stream after a seek,
                // route change, or Wi-Fi handover. Keep the listening socket alive so
                // the same SETUP can recover without restarting the receiver service.
                final Socket socket = dataServer.accept();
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

    private void deliver(byte[] packet) {
        if (discardThroughSequence >= 0 && packet.length >= 4) {
            // Type 103 uses a 24-bit wire sequence: the payload type occupies
            // the high 7 bits of the RTP second byte and the marker bit is not
            // part of the sequence number.
            int sequence = ((packet[1] & 0x7f) << 16) | ((packet[2] & 0xff) << 8)
                    | (packet[3] & 0xff);
            int distance = (sequence - discardThroughSequence) & 0x7FFFFF;
            if (distance == 0 || distance > 0x400000) {
                return;
            }
            discardThroughSequence = -1;
        }
        if (discardThroughTimestamp >= 0 && packet.length >= 8) {
            long timestamp = ((packet[4] & 0xffL) << 24) | ((packet[5] & 0xffL) << 16)
                    | ((packet[6] & 0xffL) << 8) | (packet[7] & 0xffL);
            long distance = (timestamp - discardThroughTimestamp) & 0xFFFFFFFFL;
            if (distance == 0 || distance > 0x80000000L) {
                return;
            }
            discardThroughTimestamp = -1;
        }
        int payloadLength = packet.length - 12;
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
            System.arraycopy(packet, 12 + payloadLength, tag, 0, tag.length);
            System.arraycopy(packet, 12 + payloadLength + tag.length, nonce, 0, nonce.length);
        }
        byte[] payload = new byte[payloadLength];
        System.arraycopy(packet, 12, payload, 0, payload.length);
        try {
            decryptor.decrypt(payload, 0, payload.length, tag, nonce, aad);
            if (payload.length == 4 && payload[0] == 0 && payload[1] == 0x68
                    && payload[2] == 0x34 && payload[3] == 0) {
                return;
            }
            long timestamp = ((packet[4] & 0xffL) << 24) | ((packet[5] & 0xffL) << 16)
                    | ((packet[6] & 0xffL) << 8) | (packet[7] & 0xffL);
            packetsReceived++;
            listener.onAudioFrame(payload, timestamp);
        } catch (Exception error) {
            if (packetsReceived < 5 || packetsReceived % 100 == 0) {
                ReceiverLog.w(TAG, "Buffered audio decryption failed", error);
            }
        }
    }
}
