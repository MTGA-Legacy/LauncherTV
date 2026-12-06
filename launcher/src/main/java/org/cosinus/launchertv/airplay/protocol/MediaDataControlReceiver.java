package org.cosinus.launchertv.airplay.protocol;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;

/**
 * Minimal AirPlay 2 MediaDataControl receiver. It accepts encrypted audio
 * reports and answers synchronous reports, while leaving latency selection to
 * the sender's initial stream configuration.
 */
final class MediaDataControlReceiver {

    private static final String TAG = "AirPlayMDC";
    private static final Charset ASCII = Charset.forName("US-ASCII");
    private static final int HEADER_LENGTH = 32;
    private static final int MAXIMUM_MESSAGE = 1024 * 1024;

    private final ServerSocket server;
    private final InetAddress expectedPeer;
    private final byte[] readKey;
    private final byte[] writeKey;
    private Thread acceptThread;
    private volatile Thread readerThread;
    private volatile Socket socket;
    private volatile boolean running;

    MediaDataControlReceiver(byte[] sharedSecret, long seed, InetAddress expectedPeer) throws IOException {
        if (sharedSecret == null) {
            throw new IllegalArgumentException("MediaDataControl requires an HAP shared secret");
        }
        this.expectedPeer = expectedPeer;
        byte[][] keys = HapCrypto.mediaDataControlKeys(sharedSecret, seed);
        // The sender writes with DataStream-Output and reads DataStream-Input;
        // from the receiver's perspective these directions are reversed.
        readKey = keys[0];
        writeKey = keys[1];
        server = new ServerSocket(0);
        server.setReuseAddress(true);
    }

    int port() {
        return server.getLocalPort();
    }

    void start() {
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "AirPlayMediaDataControl");
        acceptThread.start();
    }

    void stop() {
        running = false;
        try {
            server.close();
        } catch (IOException ignored) {
        }
        Socket current = socket;
        if (current != null) {
            try {
                current.close();
            } catch (IOException ignored) {
            }
        }
        Thread reader = readerThread;
        if (reader != null) {
            reader.interrupt();
        }
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
    }

    private void acceptLoop() {
        while (running) {
            Socket accepted = null;
            try {
                accepted = server.accept();
                accepted.setTcpNoDelay(true);
                accepted.setKeepAlive(true);
                if (expectedPeer != null && !expectedPeer.equals(accepted.getInetAddress())) {
                    ReceiverLog.w(TAG, "Rejecting MediaDataControl connection from "
                            + accepted.getInetAddress().getHostAddress());
                    try {
                        accepted.close();
                    } catch (IOException ignored) {
                    }
                    accepted = null;
                    continue;
                }
                Socket previous = socket;
                socket = accepted;
                if (previous != null) {
                    try {
                        previous.close();
                    } catch (IOException ignored) {
                    }
                }
                final Socket current = accepted;
                readerThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        serve(current);
                    }
                }, "AirPlayMediaDataControlReader");
                readerThread.start();
                accepted = null;
            } catch (IOException error) {
                if (running) {
                    ReceiverLog.w(TAG, "MediaDataControl accept failed", error);
                }
            } finally {
                if (accepted != null) {
                    try {
                        accepted.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private void serve(Socket current) {
        try {
            InputStream rawIn = new BufferedInputStream(current.getInputStream());
            OutputStream rawOut = new BufferedOutputStream(current.getOutputStream());
            HapFrameInputStream in = new HapFrameInputStream(rawIn, readKey);
            HapFrameOutputStream out = new HapFrameOutputStream(rawOut, writeKey);
            DataInputStream input = new DataInputStream(in);
            while (running && socket == current) {
                byte[] header = readFully(input, HEADER_LENGTH);
                if (header == null) {
                    break;
                }
                long size = unsignedInt(header, 0);
                if (size < HEADER_LENGTH || size > MAXIMUM_MESSAGE) {
                    throw new IOException("Invalid MediaDataControl size " + size);
                }
                byte[] payload = new byte[(int) size - HEADER_LENGTH];
                input.readFully(payload);
                String kind = new String(header, 4, 4, ASCII);
                String command = new String(header, 16, 4, ASCII);
                boolean valid = payload.length == 0 || isPropertyList(payload);
                ReceiverLog.d(TAG, "MediaDataControl " + kind + "/" + command
                        + " (" + payload.length + " bytes)");
                if ("sync".equals(kind)) {
                    writeReply(out, header, valid ? 0 : 1);
                }
            }
        } catch (IOException | RuntimeException error) {
            if (running && socket == current) {
                ReceiverLog.i(TAG, "MediaDataControl connection ended: " + error);
            }
        } finally {
            if (socket == current) {
                socket = null;
            }
            try {
                current.close();
            } catch (IOException ignored) {
            }
        }
    }

    private boolean isPropertyList(byte[] payload) {
        try {
            BinaryPropertyList.parse(payload);
            return true;
        } catch (RuntimeException error) {
            return false;
        }
    }

    private void writeReply(HapFrameOutputStream out, byte[] request, int status) throws IOException {
        byte[] reply = new byte[HEADER_LENGTH];
        writeInt(reply, 0, HEADER_LENGTH);
        System.arraycopy("rply".getBytes(ASCII), 0, reply, 4, 4);
        System.arraycopy(request, 8, reply, 8, 8);
        System.arraycopy(request, 16, reply, 16, 4);
        System.arraycopy(request, 20, reply, 20, 8);
        writeInt(reply, 28, status);
        out.write(reply);
        out.flush();
    }

    private static byte[] readFully(InputStream input, int length) throws IOException {
        byte[] result = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = input.read(result, offset, length - offset);
            if (count < 0) {
                return offset == 0 ? null : throwEof();
            }
            offset += count;
        }
        return result;
    }

    private static byte[] throwEof() throws EOFException {
        throw new EOFException("MediaDataControl message ended inside header");
    }

    private static long unsignedInt(byte[] data, int offset) {
        return ((data[offset] & 0xffL) << 24) | ((data[offset + 1] & 0xffL) << 16)
                | ((data[offset + 2] & 0xffL) << 8) | (data[offset + 3] & 0xffL);
    }

    private static void writeInt(byte[] data, int offset, int value) {
        data[offset] = (byte) (value >>> 24);
        data[offset + 1] = (byte) (value >>> 16);
        data[offset + 2] = (byte) (value >>> 8);
        data[offset + 3] = (byte) value;
    }
}
