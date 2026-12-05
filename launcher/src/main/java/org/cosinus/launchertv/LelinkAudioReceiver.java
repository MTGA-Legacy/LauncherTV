package org.cosinus.launchertv;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;

/** Receives the AAC-ELD RTP track used by Lelink v1 screen mirroring. */
final class LelinkAudioReceiver {

	interface Callback {
		void onAudioStarted();
		void onAudioFrame(byte[] frame);
		void onAudioStopped();
	}

	private static final int RTP_HEADER_SIZE = 12;
	private static final int MAXIMUM_PACKET_SIZE = 8192;
	private static final int AUDIO_PAYLOAD_TYPE = 96;

	private final InetAddress clientAddress;
	private final Callback callback;
	private final DatagramSocket socket;
	private final Object callbackLock = new Object();
	private Thread thread;
	private volatile boolean running;
	private boolean audioStarted;
	private boolean sequenceValid;
	private int lastSequence;
	private int clientPort = -1;

	LelinkAudioReceiver(InetAddress clientAddress, Callback callback) throws IOException {
		this.clientAddress = clientAddress;
		this.callback = callback;
		socket = new DatagramSocket(new InetSocketAddress(0));
		socket.setReceiveBufferSize(256 * 1024);
		socket.setSoTimeout(1000);
	}

	int localPort() {
		return socket.getLocalPort();
	}

	void start() {
		running = true;
		thread = new Thread(new Runnable() {
			@Override
			public void run() {
				receiveLoop();
			}
		}, "LelinkMirrorAudio");
		thread.setPriority(Thread.MAX_PRIORITY);
		thread.start();
	}

	void stop() {
		running = false;
		socket.close();
		if (thread != null) {
			thread.interrupt();
		}
		stopPlayback();
	}

	private void receiveLoop() {
		byte[] bytes = new byte[MAXIMUM_PACKET_SIZE];
		while (running) {
			DatagramPacket packet = new DatagramPacket(bytes, bytes.length);
			try {
				socket.receive(packet);
			} catch (SocketTimeoutException timeout) {
				continue;
			} catch (IOException error) {
				if (running) {
					continue;
				}
				break;
			}
			if (!clientAddress.equals(packet.getAddress()) || packet.getLength() < RTP_HEADER_SIZE) {
				continue;
			}
			byte[] data = packet.getData();
			int length = packet.getLength();
			int payloadOffset = payloadOffset(data, length);
			if (payloadOffset < 0 || (data[1] & 0x7f) != AUDIO_PAYLOAD_TYPE) {
				continue;
			}
			int payloadLength = payloadLength(data, length, payloadOffset);
			if (payloadLength <= 0 || payloadLength > 4096) {
				continue;
			}
			int sourcePort = packet.getPort();
			if (clientPort >= 0 && sourcePort != clientPort) {
				continue;
			}
			int sequence = ((data[2] & 0xff) << 8) | (data[3] & 0xff);
			if (sequenceValid && (short) (sequence - lastSequence) <= 0) {
				continue;
			}
			clientPort = sourcePort;
			lastSequence = sequence;
			sequenceValid = true;
			byte[] frame = new byte[payloadLength];
			System.arraycopy(data, payloadOffset, frame, 0, payloadLength);
			publish(frame);
		}
		stopPlayback();
	}

	private int payloadOffset(byte[] packet, int length) {
		if (((packet[0] & 0xc0) != 0x80)) {
			return -1;
		}
		int offset = RTP_HEADER_SIZE + (packet[0] & 0x0f) * 4;
		if (offset > length) {
			return -1;
		}
		if ((packet[0] & 0x10) != 0) {
			if (offset + 4 > length) {
				return -1;
			}
			int extensionLength = ((packet[offset + 2] & 0xff) << 8) | (packet[offset + 3] & 0xff);
			offset += 4 + extensionLength * 4;
		}
		return offset <= length ? offset : -1;
	}

	private int payloadLength(byte[] packet, int length, int offset) {
		int padding = 0;
		if ((packet[0] & 0x20) != 0) {
			padding = packet[length - 1] & 0xff;
			if (padding == 0 || padding > length - offset) {
				return 0;
			}
		}
		return length - offset - padding;
	}

	private void publish(byte[] frame) {
		synchronized (callbackLock) {
			if (!running) {
				return;
			}
			if (!audioStarted) {
				audioStarted = true;
				callback.onAudioStarted();
			}
			if (running) {
				callback.onAudioFrame(frame);
			}
		}
	}

	private void stopPlayback() {
		synchronized (callbackLock) {
			if (audioStarted) {
				audioStarted = false;
				callback.onAudioStopped();
			}
		}
	}
}
