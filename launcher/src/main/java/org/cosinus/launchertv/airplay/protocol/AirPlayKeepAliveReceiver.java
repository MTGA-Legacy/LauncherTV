package org.cosinus.launchertv.airplay.protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/** Receives the optional low-power AirPlay session keep-alive datagrams. */
final class AirPlayKeepAliveReceiver {

    private final DatagramSocket socket;
    private final InetAddress expectedPeer;
    private volatile boolean running;
    private Thread thread;

    AirPlayKeepAliveReceiver(InetAddress expectedPeer) throws IOException {
        this.expectedPeer = expectedPeer;
        socket = new DatagramSocket(0);
        socket.setReuseAddress(true);
        socket.setSoTimeout(1000);
    }

    int port() {
        return socket.getLocalPort();
    }

    void start() {
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                receive();
            }
        }, "AirPlayKeepAlive");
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

    private void receive() {
        byte[] buffer = new byte[512];
        while (running) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            } catch (java.net.SocketTimeoutException timeout) {
                continue;
            } catch (IOException error) {
                if (running) {
                    ReceiverLog.d("AirPlayKeepAlive", "Keep-alive receiver stopped: " + error);
                }
                return;
            }
            if (expectedPeer == null || expectedPeer.equals(packet.getAddress())) {
                ReceiverLog.d("AirPlayKeepAlive", "Keep-alive packet received");
            }
        }
    }
}
