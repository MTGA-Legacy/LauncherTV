package org.cosinus.launchertv.airplay.protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;

/** Per-session AirPlay timing endpoint for RTP/NTP and minimal PTP Delay_Req replies. */
final class TimingResponder {

    private static final String TAG = "TimingResponder";
    private final DatagramSocket socket;
    private volatile boolean running;
    private Thread thread;

    TimingResponder() throws IOException {
        socket = new DatagramSocket(new InetSocketAddress(0));
        socket.setSoTimeout(1000);
    }

    int localPort() {
        return socket.getLocalPort();
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "AirPlayTimingResponder");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        socket.close();
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    private void loop() {
        byte[] buffer = new byte[256];
        while (running) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
                int length = packet.getLength();
                if (length >= 32 && (buffer[1] & 0x7F) == 0x52) {
                    sendNtpResponse(packet, buffer);
                } else if (length >= 44 && (buffer[0] & 0x0F) == 0x01) {
                    sendPtpDelayResponse(packet, buffer);
                }
            } catch (SocketTimeoutException ignored) {
                // Recheck running.
            } catch (IOException error) {
                if (running) ReceiverLog.w(TAG, "Timing receive failed", error);
            }
        }
    }

    private void sendNtpResponse(DatagramPacket request, byte[] source) throws IOException {
        byte[] response = new byte[32];
        response[0] = (byte) 0x80;
        response[1] = (byte) 0xD3;
        response[2] = source[2];
        response[3] = source[3];
        System.arraycopy(source, 24, response, 8, 8);
        writeLong(response, 16, TimingClient.ntpNow());
        writeLong(response, 24, TimingClient.ntpNow());
        socket.send(new DatagramPacket(response, response.length, request.getAddress(), request.getPort()));
    }

    /** Replies to a PTPv2 Delay_Req with the request identity and local receive time. */
    private void sendPtpDelayResponse(DatagramPacket request, byte[] source) throws IOException {
        byte[] response = new byte[54];
        System.arraycopy(source, 0, response, 0, 34);
        response[0] = (byte) ((source[0] & 0xF0) | 0x09);
        response[2] = 0;
        response[3] = 54;
        System.arraycopy(source, 20, response, 44, 10);
        writePtpTimestamp(response, 34, System.currentTimeMillis());
        socket.send(new DatagramPacket(response, response.length, request.getAddress(), request.getPort()));
    }

    private static void writePtpTimestamp(byte[] data, int offset, long milliseconds) {
        long seconds = milliseconds / 1000L + 2208988800L;
        long nanos = (milliseconds % 1000L) * 1000000L;
        for (int i = 5; i >= 0; i--) {
            data[offset + i] = (byte) seconds;
            seconds >>>= 8;
        }
        for (int i = 3; i >= 0; i--) {
            data[offset + 6 + i] = (byte) nanos;
            nanos >>>= 8;
        }
    }

    private static void writeLong(byte[] data, int offset, long value) {
        for (int i = 7; i >= 0; i--) {
            data[offset + i] = (byte) value;
            value >>>= 8;
        }
    }
}
