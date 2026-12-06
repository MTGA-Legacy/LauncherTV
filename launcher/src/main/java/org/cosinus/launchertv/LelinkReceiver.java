/*
 * Lelink v1 receiver for MTGA LauncherTV.
 *
 * The wire format is implemented from public Lelink v1 protocol notes.
 * Lelink v2 encryption is not advertised by this receiver.
 */

package org.cosinus.launchertv;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.cosinus.launchertv.airplay.protocol.MulticastDnsResponder;
import org.json.JSONException;
import org.json.JSONObject;

/** Lelink v1 discovery, URL control and H.264 mirror receiver. */
public final class LelinkReceiver {
	private static final String TAG = "MTGA-Lelink";
	private static final Charset ASCII = Charset.forName("US-ASCII");
	private static final Charset UTF8 = Charset.forName("UTF-8");
	private static final byte[] PTBL_PREFIX = "magic-number:PTBL\r\nxor-key:0000\r\n".getBytes(ASCII);
	private static final int DISCOVERY_PORT = 25353;
	private static final int FRAME_HEADER_SIZE = 128;
	private static final int MARKER_FRAME = 262;
	private static final int MARKER_CONFIG = 4;
	private static final int MARKER_AVCC = 6;
	private static final byte[] MIRROR_AES_KEY = mirrorKey();

	interface Callback {
		void onPlay(String url, String urlId, long startSeconds, HashMap<String, String> headers);
		void onPause();
		void onResume();
		void onStop();
		void onSeek(long seconds);
		void onVolume(int volume);
		int getVolume();
		/** Current position/duration/state in Lelink text-parameter form. */
		String getPlaybackInfo();
		/** Current state and progress in Lelink reverse-channel plist form. */
		String getReverseEvent();
		void onMirrorConfig(byte[] sps, byte[] pps, int width, int height);
		void onMirrorFrame(byte[] frame, boolean keyFrame, int width, int height);
		void onMirrorAudioStarted(int sampleRate, int samplesPerFrame);
		void onMirrorAudioFrame(byte[] frame);
		void onMirrorAudioStopped();
		void onMirrorStopped();
	}

	private final Callback callback;
	private final String advertisedAddress;
	private final String deviceId = UUID.randomUUID().toString();
	private final String deviceMac = macAddress(deviceId);
	private volatile boolean running;
	private ServerSocket httpServer;
	private ServerSocket raopServer;
	private ServerSocket mirrorServer;
	private DatagramSocket discoverySocket;
	private MulticastDnsResponder mdnsResponder;
	private Thread httpThread;
	private Thread raopThread;
	private Thread mirrorThread;
	private Thread discoveryThread;
	private volatile boolean mirrorAudioSupported;
	private volatile InetAddress mirrorPeerAddress;
	private volatile long mirrorSessionId;
	private LelinkAudioReceiver mirrorAudioReceiver;
	private int httpPort;
	private int raopPort;
	private int mirrorPort;

	LelinkReceiver(String advertisedAddress, Callback callback) {
		this.advertisedAddress = advertisedAddress;
		this.callback = callback;
	}

	void start() {
		if (running) {
			return;
		}
		try {
			httpServer = new ServerSocket(0);
			raopServer = new ServerSocket(0);
			mirrorServer = new ServerSocket(0);
			httpPort = httpServer.getLocalPort();
			raopPort = raopServer.getLocalPort();
			mirrorPort = mirrorServer.getLocalPort();
			running = true;
			httpThread = startThread("LelinkHttp", new Runnable() {
				@Override
				public void run() {
					acceptLoop(httpServer, false);
				}
			});
			raopThread = startThread("LelinkRaop", new Runnable() {
				@Override
				public void run() {
					acceptLoop(raopServer, true);
				}
			});
			mirrorThread = startThread("LelinkMirror", new Runnable() {
				@Override
				public void run() {
					acceptLoop(mirrorServer, false, true);
				}
			});
			discoveryThread = startThread("LelinkDiscovery", new Runnable() {
				@Override
				public void run() {
					runDiscovery();
				}
			});
			startMdns();
			Log.i(TAG, "Lelink v1 listening http=" + httpPort + " raop=" + raopPort
					+ " mirror=" + mirrorPort);
		} catch (IOException exception) {
			Log.e(TAG, "Unable to start Lelink receiver", exception);
				stop();
		}
	}

	void stop() {
		running = false;
		close(httpServer);
		close(raopServer);
		close(mirrorServer);
		close(discoverySocket);
		if (mdnsResponder != null) {
			mdnsResponder.stop();
			mdnsResponder = null;
		}
		httpServer = null;
		raopServer = null;
		mirrorServer = null;
		discoverySocket = null;
		mirrorPeerAddress = null;
		notifyMirrorStopped();
	}

	private void startMdns() {
		try {
			InetAddress address = InetAddress.getByName(advertisedAddress);
			Map<String, String> txt = new java.util.LinkedHashMap<String, String>();
			txt.put("port", Integer.toString(httpPort));
			txt.put("version", "1");
			txt.put("w", "1920");
			txt.put("h", "1080");
			txt.put("remote", "1");
			txt.put("lelinkport", Integer.toString(httpPort));
			txt.put("devicemac", deviceMac);
			txt.put("channel", "5.0");
			txt.put("feature", "0");
			txt.put("lebofeature", "0");
			txt.put("ver", "3.18.99");
			txt.put("vv", "0");
			txt.put("devicename", "MTGA LauncherTV");
			java.util.List<MulticastDnsResponder.Service> services =
					new java.util.ArrayList<MulticastDnsResponder.Service>();
			services.add(new MulticastDnsResponder.Service("MTGA LauncherTV", "_leboremote._tcp.local",
					httpPort, MulticastDnsResponder.encodeTxtRecord(txt)));
			NetworkInterface network = NetworkInterface.getByInetAddress(address);
			mdnsResponder = new MulticastDnsResponder(address, network,
					"Lelink-" + deviceId.replace("-", "") + ".local", services);
			mdnsResponder.start();
		} catch (Exception exception) {
			Log.w(TAG, "Lelink mDNS discovery unavailable; UDP discovery remains active", exception);
			mdnsResponder = null;
		}
	}

	private Thread startThread(String name, Runnable runnable) {
		Thread thread = new Thread(runnable, name);
		thread.setDaemon(true);
		thread.start();
		return thread;
	}

	private void acceptLoop(ServerSocket server, boolean raop) {
		acceptLoop(server, raop, false);
	}

	private void acceptLoop(ServerSocket server, boolean raop, boolean mirrorData) {
		while (running && server != null) {
			try {
				Socket socket = server.accept();
				Thread thread = new Thread(new Runnable() {
					@Override
					public void run() {
						if (mirrorData) {
							handleMirrorData(socket);
						} else if (raop) {
							handleRaop(socket);
						} else {
							handleHttp(socket);
						}
					}
				}, "LelinkConnection");
				thread.setDaemon(true);
				thread.start();
			} catch (IOException exception) {
				if (running) {
					Log.w(TAG, "Lelink accept failed", exception);
				}
			}
		}
	}

	private void runDiscovery() {
		try {
			discoverySocket = new DatagramSocket(null);
			discoverySocket.setReuseAddress(true);
			discoverySocket.setBroadcast(true);
			discoverySocket.bind(new InetSocketAddress(DISCOVERY_PORT));
			discoverySocket.setSoTimeout(1000);
			long lastAnnounce = 0;
			byte[] buffer = new byte[4096];
			while (running) {
				if (System.currentTimeMillis() - lastAnnounce > 30000) {
					lastAnnounce = System.currentTimeMillis();
					sendDiscovery(discoverySocket, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT);
				}
				try {
					DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
					discoverySocket.receive(packet);
					String text = new String(packet.getData(), packet.getOffset(), packet.getLength(), UTF8);
					int jsonStart = text.indexOf('{');
					if (jsonStart < 0) {
						continue;
					}
					JSONObject request = new JSONObject(text.substring(jsonStart));
					if (!"search".equalsIgnoreCase(request.optString("type"))) {
						continue;
					}
					sendDiscovery(discoverySocket, packet.getAddress(), packet.getPort());
				} catch (SocketTimeoutException ignored) {
					// Recheck running and periodic announcement.
				} catch (JSONException exception) {
					Log.d(TAG, "Ignoring malformed discovery packet");
				}
			}
		} catch (IOException exception) {
			if (running) {
				Log.w(TAG, "Lelink UDP discovery unavailable; mDNS and HTTP remain active", exception);
			}
		}
	}

	private void sendDiscovery(DatagramSocket socket, InetAddress address, int port) {
		try {
			JSONObject response = new JSONObject();
			String ip = advertisedAddress;
			response.put("type", "receiver");
			response.put("ip", ip);
			response.put("deviceip", ip);
			response.put("port", httpPort);
			response.put("lelinkport", httpPort);
			response.put("raop", raopPort);
			response.put("mirror", mirrorPort);
			response.put("name", "MTGA LauncherTV");
			response.put("devicename", "MTGA LauncherTV");
				response.put("devicemac", deviceMac);
			response.put("deviceid", deviceId.replace("-", "").toUpperCase(Locale.US));
			response.put("version", "1");
			response.put("ver", "3.18.99");
			response.put("vv", "0");
			response.put("w", 1920);
			response.put("h", 1080);
				response.put("features", 223);
				response.put("mst", 2);
				response.put("channel", "5.0");
				response.put("lebofeature", 0);
				response.put("packagename", "");
				response.put("u", "");
				response.put("appinfo", "");
				response.put("htv", 0);
				response.put("atv", 0);
				response.put("etv", "");
				response.put("hmd", "");
				response.put("hstv", "");
				response.put("a", "");
				response.put("t", "");
				response.put("tunnels", 0);
				response.put("drainage", 0);
				response.put("omd", "");
			response.put("remote", 1);
			response.put("feature", 0);
			byte[] body = response.toString().getBytes(UTF8);
			byte[] payload = new byte[PTBL_PREFIX.length + body.length];
			System.arraycopy(PTBL_PREFIX, 0, payload, 0, PTBL_PREFIX.length);
			System.arraycopy(body, 0, payload, PTBL_PREFIX.length, body.length);
			socket.send(new DatagramPacket(payload, payload.length, address, port));
		} catch (Exception exception) {
			Log.w(TAG, "Lelink discovery response failed", exception);
		}
	}

	private void handleHttp(Socket socket) {
		try {
			Request request = Request.read(socket);
			if (request == null) {
				return;
			}
			String path = request.path;
			if ("/server-info".equals(path)) {
				writeResponse(socket, 200, "text/x-apple-plist+xml", serverInfo().getBytes(UTF8));
			} else if ("/playback-info".equals(path)) {
				writeResponse(socket, 200, "text/parameters", callback.getPlaybackInfo().getBytes(UTF8));
			} else if ("/lelink-player-info".equals(path) || "/lelink-playinfo".equals(path)
					|| "/lelink-info".equals(path)) {
				writeResponse(socket, 200, "application/plist+xml", playerInfo().getBytes(UTF8));
			} else if ("/lelink-mirror-status".equals(path)) {
				writeResponse(socket, 200, "application/json", "{\"state\":\"ready\"}".getBytes(UTF8));
			} else if ("/play".equals(path)) {
				String bodyText = new String(request.body, UTF8).trim();
				if (bodyText.startsWith("{") && bodyText.endsWith("}")) {
					handleVideoInfo(request.body, request.headers);
					writeResponse(socket, 200, "text/parameters", new byte[0]);
					return;
				}
				Map<String, String> values = textParameters(request.body);
				String url = value(values, "content-location");
				if (url == null || url.length() == 0) {
					url = request.headers.get("content-location");
				}
				String urlId = value(values, "content-urlid");
				if (urlId == null) urlId = value(values, "urlid");
				if (urlId == null) urlId = request.headers.get("content-urlid");
				String startPosition = value(values, "start-position");
				if (startPosition == null) startPosition = request.headers.get("start-position");
				for (String name : new String[]{"user-agent", "referer", "cookie", "origin",
						"authorization", "accept", "accept-language", "header", "headers"}) {
					if (value(values, name) == null && request.headers.get(name) != null) {
						values.put(name, request.headers.get(name));
					}
				}
				callback.onPlay(url, urlId, parseSeconds(startPosition), parameterHeaders(values));
				writeResponse(socket, 200, "text/parameters", new byte[0]);
			} else if ("/send_videoInfo".equalsIgnoreCase(path)) {
				handleVideoInfo(request.body, request.headers);
				writeResponse(socket, 200, "text/parameters", new byte[0]);
			} else if ("/stop".equals(path) || "/app_stop_url".equals(path)
					|| "/close_cast".equals(path)) {
				callback.onStop();
				writeResponse(socket, 200, "text/parameters", new byte[0]);
			} else if ("/rate".equals(path)) {
				if ("0".equals(request.query.get("value"))) {
					callback.onPause();
				} else {
					callback.onResume();
				}
				writeResponse(socket, 200, "text/parameters", callback.getPlaybackInfo().getBytes(UTF8));
			} else if ("/scrub".equals(path)) {
				Map<String, String> values = request.query;
				if (request.body.length > 0) {
					values = textParameters(request.body);
				}
				if (values.containsKey("position")) {
					callback.onSeek(parseSeconds(values.get("position")));
				}
				if (values.containsKey("volume")) {
					callback.onVolume(parseVolume(values.get("volume")));
				}
					writeResponse(socket, 200, "text/parameters", callback.getPlaybackInfo().getBytes(UTF8));
				} else if ("/add_volume".equals(path) || "/volume_up".equals(path)) {
					callback.onVolume(Math.min(100, callback.getVolume() + 5));
					writeResponse(socket, 200, "text/parameters", callback.getPlaybackInfo().getBytes(UTF8));
				} else if ("/sub_volume".equals(path) || "/volume_down".equals(path)) {
					callback.onVolume(Math.max(0, callback.getVolume() - 5));
					writeResponse(socket, 200, "text/parameters", callback.getPlaybackInfo().getBytes(UTF8));
			} else if ("/ping".equals(path) || "/info".equals(path)) {
				writeResponse(socket, 200, "text/parameters", new byte[0]);
			} else if ("/heartbat".equals(path) || "/feedback".equals(path)
					|| "/lelink-feedback".equals(path)) {
				writeResponse(socket, 200, "text/parameters", callback.getPlaybackInfo().getBytes(UTF8));
			} else if ("/reverse".equals(path)) {
				handleReverse(socket);
			} else {
				writeResponse(socket, 200, "text/parameters", new byte[0]);
			}
		} catch (Exception exception) {
			Log.w(TAG, "Lelink HTTP request failed", exception);
			try {
				writeResponse(socket, 500, "text/plain", "error".getBytes(UTF8));
			} catch (IOException ignored) {
				// Socket is already closed.
			}
		} finally {
			close(socket);
		}
	}

	private void handleReverse(Socket socket) throws IOException {
		BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
		String handshake = "HTTP/1.1 101 Switching Protocols\r\n"
				+ "Upgrade: PTTH/1.0\r\nConnection: Upgrade\r\n\r\n";
		output.write(handshake.getBytes(ASCII));
		output.flush();
		while (running && !socket.isClosed()) {
			String event = callback.getReverseEvent();
			output.write(event.getBytes(UTF8));
			output.flush();
			try {
				Thread.sleep(2000);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				break;
			}
		}
	}

	private void handleVideoInfo(byte[] body, Map<String, String> requestHeaders) throws JSONException {
		JSONObject json = new JSONObject(new String(body, UTF8));
		String url = json.optString("playUrl", json.optString("url", ""));
		String urlId = json.optString("urlID", json.optString("urlId", json.optString("contentUrlId", "")));
		long start = json.optLong("mStartPosition", json.optLong("startPosition", 0));
		HashMap<String, String> headers = jsonHeaders(json);
		mergeRequestHeaders(headers, requestHeaders);
		callback.onPlay(url, urlId, start, headers);
	}

	/** Extracts HTTP headers carried by Lelink's JSON URL push. */
	private static HashMap<String, String> jsonHeaders(JSONObject json) throws JSONException {
		Object raw = json.opt("header");
		if (raw == null || raw == JSONObject.NULL) {
			raw = json.opt("headers");
		}
		HashMap<String, String> headers = headerValues(raw);
		for (String name : new String[]{"User-Agent", "Referer", "Cookie", "Origin",
				"Authorization", "Accept", "Accept-Language", "Range"}) {
			String value = json.optString(name, "");
			if (value.length() == 0) {
				value = json.optString(name.toLowerCase(Locale.US), "");
			}
			if (value.length() > 0 && !headers.containsKey(name)) {
				headers.put(name, value);
			}
		}
		return headers;
	}

	private static void mergeRequestHeaders(HashMap<String, String> headers,
			Map<String, String> requestHeaders) {
		if (requestHeaders == null) {
			return;
		}
		for (String name : new String[]{"user-agent", "referer", "cookie", "origin",
				"authorization", "accept", "accept-language", "range"}) {
			String value = requestHeaders.get(name);
			if (value != null && value.length() > 0 && !containsHeaderIgnoreCase(headers, name)) {
				headers.put(name, value);
			}
		}
	}

	private static boolean containsHeaderIgnoreCase(Map<String, String> headers, String name) {
		for (String key : headers.keySet()) {
			if (name.equalsIgnoreCase(key)) {
				return true;
			}
		}
		return false;
	}

	private static HashMap<String, String> headerValues(Object raw) throws JSONException {
		HashMap<String, String> headers = new HashMap<String, String>();
		if (raw == null || raw == JSONObject.NULL) {
			return headers;
		}
		if (raw instanceof JSONObject) {
			JSONObject object = (JSONObject) raw;
			java.util.Iterator<String> keys = object.keys();
			while (keys.hasNext()) {
				String key = keys.next();
				String value = object.optString(key, "");
				if (key.length() > 0 && value.length() > 0) {
					headers.put(key, value);
				}
			}
			return headers;
		}
		String text = String.valueOf(raw).trim();
		if (text.length() == 0) {
			return headers;
		}
		// Some SDK versions encode the object as a JSON string.
		if (text.startsWith("{") && text.endsWith("}")) {
			try {
				return headerValues(new JSONObject(text));
			} catch (JSONException ignored) {
				// Fall through to plain header lines.
			}
		}
		for (String line : text.split("\\r?\\n|\\r|,")) {
			int separator = line.indexOf(':');
			if (separator <= 0) {
				continue;
			}
			String key = line.substring(0, separator).trim();
			String value = line.substring(separator + 1).trim();
			if (key.length() > 0 && value.length() > 0) {
				headers.put(key, value);
			}
		}
		return headers;
	}

	private void handleRaop(Socket socket) {
		try {
			BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
			while (running) {
				Request request = Request.read(input);
				if (request == null) {
					break;
				}
				String body = "";
				if ("GET".equals(request.method) && "/stream.xml".equals(request.path)) {
					body = mirrorInfo();
				} else if ("GET".equals(request.method) && request.path.startsWith("/stream")) {
					body = streamDescription();
				}
				String cseq = request.headers.get("cseq");
				if (cseq == null || cseq.length() == 0) {
					cseq = "0";
				}
				String extra = "CSeq: " + cseq + "\r\nSession: " + deviceId + "\r\n";
				String responseType = "text/x-apple-plist+xml";
				if ("GET_PARAMETER".equals(request.method) || "SET_PARAMETER".equals(request.method)) {
					responseType = "text/parameters";
					body = callback.getPlaybackInfo();
				}
				if ("SETUP".equals(request.method)) {
					if (request.path.toLowerCase(Locale.US).contains("/audio")) {
						int audioPort = startMirrorAudio(socket.getInetAddress());
						if (audioPort < 0) {
							writeResponse(socket, request.protocol, 415, "text/plain", new byte[0], extra);
							continue;
						}
						String transport = value(request.headers, "transport");
						if (transport == null || transport.length() == 0) {
							transport = "RTP/AVP/UDP;unicast;mode=screen";
						} else if (transport.endsWith(";")) {
							transport = transport.substring(0, transport.length() - 1);
						}
						extra += "Transport: " + transport + ";server_port=" + audioPort
								+ ";control_port=" + mirrorAudioControlPort()
								+ ";timing_port=" + mirrorAudioTimingPort() + "\r\n";
					} else {
						// The separate mirror data socket must belong to the same sender
						// that negotiated this RTSP session.
						ensureMirrorSession(socket.getInetAddress());
						extra += "Transport: RTP/AVP/TCP;unicast;mode=record;server_port=" + mirrorPort + "\r\n";
					}
				}
				if ("ANNOUNCE".equals(request.method)) {
					beginMirrorSession(socket.getInetAddress());
					mirrorAudioSupported = false;
					stopMirrorAudio();
					mirrorAudioSupported = supportsMirrorAudio(request.body);
					Log.i(TAG, "Lelink mirror audio " + (mirrorAudioSupported ? "AAC-ELD/44100" : "unsupported SDP"));
				}
				if ("OPTIONS".equals(request.method)) {
					extra += "Public: OPTIONS, ANNOUNCE, SETUP, RECORD, TEARDOWN, GET_PARAMETER, SET_PARAMETER\r\n";
				}
				writeResponse(socket, request.protocol, 200, responseType, body.getBytes(UTF8), extra);
				if ("RECORD".equals(request.method)) {
					callback.onMirrorConfig(new byte[0], new byte[0], 1920, 1080);
				}
				if ("TEARDOWN".equals(request.method)) {
					notifyMirrorStopped();
					break;
				}
			}
		} catch (IOException exception) {
			Log.d(TAG, "Lelink RTSP closed");
		} finally {
			close(socket);
		}
	}

	private void handleMirrorData(Socket socket) {
		byte[] mirrorIv = null;
		long sessionId = mirrorSessionId;
		try {
			InetAddress expectedPeer = mirrorPeerAddress;
			if (expectedPeer == null || !expectedPeer.equals(socket.getInetAddress())) {
				Log.w(TAG, "Rejecting mirror data connection from "
						+ socket.getInetAddress().getHostAddress());
				return;
			}
			BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
			Request request = Request.read(input);
			if (request == null) {
				return;
			}
			mirrorIv = mirrorIv(request.headers.get("stream-time"));
			byte[] initialBody = "/stream.xml".equals(request.path)
					? mirrorInfo().getBytes(UTF8) : streamDescription().getBytes(UTF8);
			String cseq = request.headers.get("cseq");
			String responseHeaders = (cseq == null ? "" : "CSeq: " + cseq + "\r\n")
					+ "Session: " + deviceId + "\r\n";
			writeResponse(socket, 200, "text/x-apple-plist+xml", initialBody, responseHeaders);
			byte[] header = new byte[FRAME_HEADER_SIZE];
			while (running) {
				input.mark(5);
				byte[] prefix = new byte[5];
				if (!readFully(input, prefix, 0, prefix.length)) {
					break;
				}
				input.reset();
				String prefixText = new String(prefix, ASCII);
				if ("POST ".equals(prefixText) || "GET /".equals(prefixText)
						|| "PUT /".equals(prefixText)) {
					Request control = Request.read(input);
					if (control == null) {
						break;
					}
					handleMirrorControl(socket, control);
					continue;
				}
				if (!readFully(input, header, 0, header.length)) {
					break;
				}
				int frameLength = littleInt(header, 0);
				int marker = littleUnsignedShort(header, 6);
				int width = Math.max(1, Math.round(littleFloat(header, 16)));
				int height = Math.max(1, Math.round(littleFloat(header, 20)));
				boolean keyFrame = header[127] != 0;
				if (marker == MARKER_FRAME) {
					if (frameLength == 0) {
						continue;
					}
					int size = readPayloadSize(input, frameLength);
					if (size <= 0 || size > 8 * 1024 * 1024) {
						break;
					}
					byte[] payload = new byte[size];
					if (!readFully(input, payload, 0, size)) {
						break;
					}
					keyFrame = keyFrame || isH264KeyFrame(payload);
					if (keyFrame && mirrorIv != null) {
						payload = decryptMirrorKeyFrame(payload, mirrorIv);
					}
					callback.onMirrorFrame(toAnnexB(payload), keyFrame, width, height);
				} else if (marker == MARKER_CONFIG) {
					byte[][] sets = readLegacyConfig(input);
					if (sets != null) {
						callback.onMirrorConfig(sets[0], sets[1], width, height);
					}
				} else if (marker == MARKER_AVCC) {
					int size = readPayloadSize(input, frameLength);
					if (size <= 0 || size > 1024 * 1024) {
						break;
					}
					byte[] config = new byte[size];
					if (!readFully(input, config, 0, size)) {
						break;
					}
					byte[][] sets = parseConfig(config, true);
					if (sets != null) {
						callback.onMirrorConfig(sets[0], sets[1], width, height);
					}
				} else if (marker != 0) {
					Log.w(TAG, "Ignoring unknown Lelink mirror marker " + marker);
				}
			}
		} catch (IOException exception) {
			Log.d(TAG, "Lelink mirror data closed");
		} finally {
			notifyMirrorStopped(sessionId);
			close(socket);
		}
	}

	private void handleMirrorControl(Socket socket, Request request) throws IOException {
		String body = "/stream.xml".equals(request.path)
				? mirrorInfo() : "";
		String cseq = request.headers.get("cseq");
		String extra = cseq == null ? "" : "CSeq: " + cseq + "\r\n";
		writeResponse(socket, 200, "text/x-apple-plist+xml", body.getBytes(UTF8), extra);
	}

	private int startMirrorAudio(InetAddress clientAddress) throws IOException {
		synchronized (this) {
			if (!mirrorAudioSupported) {
				return -1;
			}
			if (mirrorAudioReceiver != null) {
				return mirrorAudioReceiver.localPort();
			}
			final long sessionId = mirrorSessionId;
			LelinkAudioReceiver receiver = new LelinkAudioReceiver(clientAddress,
				new LelinkAudioReceiver.Callback() {
					@Override
					public void onAudioStarted() {
						if (isCurrentMirrorSession(sessionId)) {
							callback.onMirrorAudioStarted(44100, 480);
						}
					}

					@Override
					public void onAudioFrame(byte[] frame) {
						if (isCurrentMirrorSession(sessionId)) {
							callback.onMirrorAudioFrame(frame);
						}
					}

					@Override
					public void onAudioStopped() {
						if (isCurrentMirrorSession(sessionId)) {
							callback.onMirrorAudioStopped();
						}
					}
				});
			mirrorAudioReceiver = receiver;
			receiver.start();
			return receiver.localPort();
		}
	}

	private synchronized int mirrorAudioControlPort() {
		return mirrorAudioReceiver == null ? -1 : mirrorAudioReceiver.controlPort();
	}

	private synchronized int mirrorAudioTimingPort() {
		return mirrorAudioReceiver == null ? -1 : mirrorAudioReceiver.timingPort();
	}

	private void stopMirrorAudio() {
		LelinkAudioReceiver receiver;
		synchronized (this) {
			receiver = mirrorAudioReceiver;
			mirrorAudioReceiver = null;
		}
		if (receiver != null) {
			receiver.stop();
		}
	}

	private void notifyMirrorStopped() {
		synchronized (this) {
			mirrorSessionId++;
			mirrorPeerAddress = null;
			mirrorAudioSupported = false;
		}
		stopMirrorAudio();
		callback.onMirrorStopped();
	}

	private void beginMirrorSession(InetAddress peer) {
		synchronized (this) {
			mirrorSessionId++;
			mirrorPeerAddress = peer;
		}
		stopMirrorAudio();
		callback.onMirrorStopped();
	}

	private void ensureMirrorSession(InetAddress peer) {
		boolean changed;
		synchronized (this) {
			changed = mirrorPeerAddress == null || !mirrorPeerAddress.equals(peer);
			if (changed) {
				mirrorSessionId++;
				mirrorPeerAddress = peer;
			}
		}
		if (changed) {
			stopMirrorAudio();
			callback.onMirrorStopped();
		}
	}

	private boolean isCurrentMirrorSession(long sessionId) {
		return sessionId == mirrorSessionId;
	}

	private void notifyMirrorStopped(long sessionId) {
		synchronized (this) {
			if (sessionId != mirrorSessionId) {
				return;
			}
			mirrorSessionId++;
			mirrorPeerAddress = null;
			mirrorAudioSupported = false;
		}
		stopMirrorAudio();
		callback.onMirrorStopped();
	}

	private static boolean supportsMirrorAudio(byte[] sdp) {
		String text = new String(sdp, UTF8).toLowerCase(Locale.US);
		boolean mapping = false;
		boolean format = false;
		for (String line : text.split("\\r?\\n")) {
			String value = line.trim();
			if (value.startsWith("a=rtpmap:96") && value.contains("mpeg4-generic/44100/2")) {
				mapping = true;
			} else if (value.startsWith("a=fmtp:96") && value.contains("mode=aac-eld")
					&& value.contains("constantduration=480")) {
				format = true;
			}
		}
		return mapping && format;
	}

	/** Lelink v1 encrypts a block-aligned part of each IDR frame, leaving the NAL header and tail clear. */
	private static byte[] decryptMirrorKeyFrame(byte[] payload, byte[] iv) {
		int header = nalHeaderOffset(payload);
		if (header < 0) {
			return payload;
		}
		int encryptedLength = (payload.length - header - 1) / 32 * 16;
		if (encryptedLength < 16 || header + 1 + encryptedLength > payload.length) {
			return payload;
		}
		try {
			Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
			cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(MIRROR_AES_KEY, "AES"),
					new IvParameterSpec(iv));
			byte[] decrypted = cipher.doFinal(payload, header + 1, encryptedLength);
			byte[] result = payload.clone();
			System.arraycopy(decrypted, 0, result, header + 1, decrypted.length);
			return result;
		} catch (Exception error) {
			Log.w(TAG, "Unable to decrypt Lelink key frame", error);
			return payload;
		}
	}

	private static byte[] toAnnexB(byte[] payload) {
		if (payload.length >= 4 && payload[0] == 0 && payload[1] == 0
				&& payload[2] == 0 && payload[3] == 1) {
			return payload;
		}
		if (payload.length >= 3 && payload[0] == 0 && payload[1] == 0 && payload[2] == 1) {
			return payload;
		}
		byte[] result = new byte[payload.length + 4];
		result[0] = 0;
		result[1] = 0;
		result[2] = 0;
		result[3] = 1;
		System.arraycopy(payload, 0, result, 4, payload.length);
		return result;
	}

	private static boolean isH264KeyFrame(byte[] payload) {
		int offset = nalHeaderOffset(payload);
		return offset >= 0 && (payload[offset] & 0x1f) == 5;
	}

	private static int nalHeaderOffset(byte[] payload) {
		if (payload.length == 0) {
			return -1;
		}
		if (payload.length >= 4 && payload[0] == 0 && payload[1] == 0
				&& payload[2] == 0 && payload[3] == 1) {
			return 4;
		}
		if (payload.length >= 3 && payload[0] == 0 && payload[1] == 0 && payload[2] == 1) {
			return 3;
		}
		return 0;
	}

	private static byte[] mirrorKey() {
		try {
			byte[] digest = MessageDigest.getInstance("MD5").digest("Happycast/1.0".getBytes(UTF8));
			for (int index = 0; index < digest.length; index++) {
				digest[index] ^= 0x78;
			}
			return digest;
		} catch (Exception error) {
			throw new AssertionError(error);
		}
	}

	private static byte[] mirrorIv(String streamTime) {
		if (streamTime == null || streamTime.length() == 0) {
			return null;
		}
		try {
			byte[] digest = MessageDigest.getInstance("MD5").digest(streamTime.getBytes(UTF8));
			for (int index = 0; index < digest.length; index++) {
				digest[index] ^= 0x78;
			}
			return digest;
		} catch (Exception error) {
			Log.w(TAG, "Unable to derive Lelink mirror IV", error);
			return null;
		}
	}

	private static int readPayloadSize(InputStream input, int frameLength) throws IOException {
		input.mark(4);
		byte[] prefix = new byte[4];
		if (!readFully(input, prefix, 0, 4)) {
			return -1;
		}
		int prefixed = ByteBuffer.wrap(prefix).order(ByteOrder.BIG_ENDIAN).getInt();
		if (frameLength > 4 && prefixed == frameLength - 4) {
			return prefixed;
		}
		if (prefixed == frameLength) {
			return prefixed;
		}
		input.reset();
		return frameLength;
	}

	private static byte[][] parseConfig(byte[] data, boolean avcc) {
		try {
			if (avcc) {
				if (data.length < 8 || data[0] != 1) {
					return null;
				}
				int offset = 6;
				int spsCount = data[5] & 0x1f;
				if (spsCount == 0 || offset + 2 > data.length) {
					return null;
				}
				int spsLength = unsignedShort(data, offset);
				offset += 2;
				if (spsLength <= 0 || offset + spsLength + 1 > data.length) {
					return null;
				}
				byte[] sps = copy(data, offset, spsLength);
				offset += spsLength;
				int ppsCount = data[offset++] & 0xff;
				if (ppsCount == 0) {
					return null;
				}
				byte[] pps = null;
				for (int index = 0; index < ppsCount; index++) {
					if (offset + 2 > data.length) {
						return null;
					}
					int ppsLength = unsignedShort(data, offset);
					offset += 2;
					if (ppsLength <= 0 || offset + ppsLength > data.length) {
						return null;
					}
					pps = copy(data, offset, ppsLength);
					offset += ppsLength;
				}
				return new byte[][] {sps, pps};
			}
			int offset = 4;
			if (data.length < offset + 4 || data[offset] != (byte) 0xff
					|| data[offset + 1] != (byte) 0xe1) {
				return null;
			}
			offset += 2;
			int spsLength = unsignedShort(data, offset);
			offset += 2;
			if (spsLength <= 0 || offset + spsLength + 3 > data.length) {
				return null;
			}
			byte[] sps = copy(data, offset, spsLength);
			offset += spsLength;
			int count = data[offset++] & 0xff;
			if (count == 0 || offset + 2 > data.length) {
				return null;
			}
			int ppsLength = unsignedShort(data, offset);
			offset += 2;
			if (ppsLength <= 0 || offset + ppsLength > data.length) {
				return null;
			}
			byte[] pps = copy(data, offset, ppsLength);
			return count > 0 ? new byte[][] {sps, pps} : null;
		} catch (RuntimeException exception) {
			return null;
		}
	}

	private static byte[][] readLegacyConfig(InputStream input) throws IOException {
		byte[] fixed = new byte[4];
		if (!readFully(input, fixed, 0, fixed.length)) {
			return null;
		}
		byte[] marker = new byte[2];
		if (!readFully(input, marker, 0, marker.length)
				|| marker[0] != (byte) 0xff || marker[1] != (byte) 0xe1) {
			return null;
		}
		byte[] length = new byte[2];
		if (!readFully(input, length, 0, length.length)) {
			return null;
		}
		int spsLength = unsignedShort(length, 0);
		if (spsLength <= 0 || spsLength > 1024 * 1024) {
			return null;
		}
		byte[] sps = new byte[spsLength];
		if (!readFully(input, sps, 0, sps.length)) {
			return null;
		}
		byte[] count = new byte[1];
		if (!readFully(input, count, 0, 1) || count[0] == 0) {
			return null;
		}
		byte[] pps = null;
		for (int index = 0; index < (count[0] & 0xff); index++) {
			if (!readFully(input, length, 0, length.length)) {
				return null;
			}
			int ppsLength = unsignedShort(length, 0);
			if (ppsLength <= 0 || ppsLength > 1024 * 1024) {
				return null;
			}
			pps = new byte[ppsLength];
			if (!readFully(input, pps, 0, pps.length)) {
				return null;
			}
		}
		return new byte[][] {sps, pps};
	}

	private static byte[] copy(byte[] value, int offset, int length) {
		byte[] result = new byte[length];
		System.arraycopy(value, offset, result, 0, length);
		return result;
	}

	private static int unsignedShort(byte[] value, int offset) {
		return ((value[offset] & 0xff) << 8) | (value[offset + 1] & 0xff);
	}

	private static int littleInt(byte[] value, int offset) {
		return (value[offset] & 0xff) | ((value[offset + 1] & 0xff) << 8)
				| ((value[offset + 2] & 0xff) << 16) | ((value[offset + 3] & 0xff) << 24);
	}

	private static int littleUnsignedShort(byte[] value, int offset) {
		return (value[offset] & 0xff) | ((value[offset + 1] & 0xff) << 8);
	}

	private static float littleFloat(byte[] value, int offset) {
		return ByteBuffer.wrap(value, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat();
	}

	private static boolean readFully(InputStream input, byte[] buffer, int offset, int length)
			throws IOException {
		while (length > 0) {
			int count = input.read(buffer, offset, length);
			if (count < 0) {
				return false;
			}
			offset += count;
			length -= count;
		}
		return true;
	}

	private String streamDescription() {
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist><dict>"
				+ "<key>streams</key><array><dict><key>dataPort</key><integer>"
				+ mirrorPort + "</integer><key>controlPort</key><integer>" + mirrorPort
				+ "</integer><key>type</key><integer>110</integer></dict></array></dict></plist>";
	}

	private String mirrorInfo() {
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist><dict>"
				+ "<key>width</key><integer>1920</integer><key>height</key><integer>1080</integer>"
				+ "<key>refreshRate</key><real>60</real></dict></plist>";
	}

	private static String serverInfo() {
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict>"
				+ "<key>features</key><string>0x0</string><key>protovers</key><string>1.0</string>"
				+ "<key>srcvers</key><string>1.0</string><key>name</key><string>MTGA LauncherTV</string>"
				+ "</dict></plist>";
	}

	private String playerInfo() {
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict>"
				+ "<key>ast</key><integer>1</integer>"
				+ "<key>atv</key><integer>0</integer>"
				+ "<key>name</key><string>MTGA LauncherTV</string>"
				+ "<key>width</key><integer>1920</integer><key>height</key><integer>1080</integer>"
				+ "<key>refresh-rate</key><integer>60</integer>"
				+ "<key>displays</key><array><dict><key>width</key><integer>1920</integer>"
				+ "<key>height</key><integer>1080</integer><key>refresh-rate</key><integer>60</integer>"
				+ "</dict></array>"
				+ "<key>etv</key><integer>1</integer><key>htv</key><integer>1</integer>"
				+ "<key>mst</key><integer>2</integer><key>hstv</key><string>320.00</string>"
				+ "<key>version</key><string>1</string><key>vv</key><integer>0</integer>"
				+ "<key>features</key><integer>223</integer>"
				+ "<key>device-id</key><string>" + deviceId + "</string>"
				+ "</dict></plist>";
	}

	private static String macAddress(String id) {
		String hex = id.replace("-", "").toUpperCase(Locale.US);
		StringBuilder result = new StringBuilder(17);
		for (int index = 0; index < 12; index += 2) {
			if (index > 0) {
				result.append(':');
			}
			result.append(hex.substring(index, index + 2));
		}
		return result.toString();
	}

	private static Map<String, String> textParameters(byte[] body) {
		Map<String, String> values = new HashMap<String, String>();
		String text = new String(body, UTF8);
		String[] lines = text.split("\\r?\\n");
		for (String line : lines) {
			int separator = line.indexOf(':');
			if (separator > 0) {
				values.put(line.substring(0, separator).trim().toLowerCase(Locale.US),
						line.substring(separator + 1).trim());
			}
		}
		return values;
	}

	private static String value(Map<String, String> values, String key) {
		return values.get(key.toLowerCase(Locale.US));
	}

	private static HashMap<String, String> parameterHeaders(Map<String, String> values) {
		HashMap<String, String> headers = new HashMap<String, String>();
		try {
			String encoded = value(values, "header");
			if (encoded == null) {
				encoded = value(values, "headers");
			}
			headers.putAll(headerValues(encoded));
		} catch (JSONException ignored) {
			// Invalid optional header text does not invalidate the media URL.
		}
		String[] names = new String[]{"user-agent", "referer", "cookie", "origin",
				"authorization", "accept", "accept-language"};
		for (String name : names) {
			String header = value(values, name);
			if (header != null && header.length() > 0) {
				headers.put(name, header);
			}
		}
		return headers;
	}

	private static long parseSeconds(String value) {
		if (value == null || value.length() == 0) {
			return 0;
		}
		try {
			String[] parts = value.split(":");
			long result = 0;
			for (String part : parts) {
				result = result * 60 + Long.parseLong(part.trim());
			}
			return result;
		} catch (NumberFormatException exception) {
			try {
				return (long) Double.parseDouble(value);
			} catch (NumberFormatException ignored) {
				return 0;
			}
		}
	}

	private static int parseVolume(String value) {
		try {
			return Math.max(0, Math.min(100, Integer.parseInt(value)));
		} catch (NumberFormatException exception) {
			return 50;
		}
	}

	private static void writeResponse(Socket socket, int code, String type, byte[] body)
			throws IOException {
		writeResponse(socket, "HTTP/1.1", code, type, body, "");
	}

	private static void writeResponse(Socket socket, int code, String type, byte[] body,
			String extra) throws IOException {
		writeResponse(socket, "HTTP/1.1", code, type, body, extra);
	}

	private static void writeRtspResponse(Socket socket, int code, String type, byte[] body,
			String extra) throws IOException {
		writeResponse(socket, "RTSP/1.0", code, type, body, extra);
	}

	private static void writeResponse(Socket socket, String protocol, int code, String type,
			byte[] body, String extra) throws IOException {
		BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
		String reason = code == 200 ? "OK" : code == 415 ? "Unsupported Media Type"
				: code == 500 ? "Internal Server Error" : "Bad Request";
		String header = protocol + " " + code + " " + reason + "\r\n"
				+ extra + "Content-Type: " + type + "\r\nContent-Length: " + body.length
				+ "\r\nConnection: keep-alive\r\n\r\n";
		output.write(header.getBytes(ASCII));
		output.write(body);
		output.flush();
	}

	private static void close(ServerSocket socket) {
		if (socket != null) {
			try {
				socket.close();
			} catch (IOException ignored) {
				// Closing a server is best effort.
			}
		}
	}

	private static void close(DatagramSocket socket) {
		if (socket != null) {
			socket.close();
		}
	}

	private static void close(Socket socket) {
		if (socket != null) {
			try {
				socket.close();
			} catch (IOException ignored) {
				// Closing a client is best effort.
			}
		}
	}

	private static final class Request {
		private String method;
		private String path;
		private String protocol;
		private Map<String, String> headers = new HashMap<String, String>();
		private Map<String, String> query = new HashMap<String, String>();
		private byte[] body;

		private static Request read(Socket socket) throws IOException {
			return read(new BufferedInputStream(socket.getInputStream()));
		}

		private static Request read(InputStream input) throws IOException {
			ByteArrayOutputStream head = new ByteArrayOutputStream();
			int previous = -1;
			int value;
			while ((value = input.read()) >= 0) {
				head.write(value);
				if (previous == '\r' && value == '\n') {
					byte[] bytes = head.toByteArray();
					int length = bytes.length;
					if (length >= 4 && bytes[length - 4] == '\r' && bytes[length - 3] == '\n'
							&& bytes[length - 2] == '\r' && bytes[length - 1] == '\n') {
						return parse(bytes, input);
					}
				}
				previous = value;
			}
			return null;
		}

		private static Request parse(byte[] bytes, InputStream input) throws IOException {
			String text = new String(bytes, ASCII);
			String[] lines = text.split("\\r\\n");
			if (lines.length == 0) {
				return null;
			}
			String[] first = lines[0].split(" ");
			if (first.length < 2) {
				return null;
			}
			Request request = new Request();
			request.method = first[0];
			request.protocol = first.length > 2 ? first[2] : "HTTP/1.1";
			String target = first[1];
			int question = target.indexOf('?');
			request.path = question < 0 ? target : target.substring(0, question);
			while (request.path.length() > 1 && request.path.endsWith("/")) {
				request.path = request.path.substring(0, request.path.length() - 1);
			}
			if (question >= 0) {
				String[] parameters = target.substring(question + 1).split("&");
				for (String parameter : parameters) {
					int equals = parameter.indexOf('=');
					if (equals > 0) {
						request.query.put(parameter.substring(0, equals), parameter.substring(equals + 1));
					}
				}
			}
			for (int index = 1; index < lines.length; index++) {
				int colon = lines[index].indexOf(':');
				if (colon > 0) {
					request.headers.put(lines[index].substring(0, colon).trim().toLowerCase(Locale.US),
							lines[index].substring(colon + 1).trim());
				}
			}
			int contentLength = 0;
			try {
				contentLength = Integer.parseInt(value(request.headers, "content-length"));
			} catch (NumberFormatException ignored) {
				// No request body.
			}
			request.body = new byte[Math.max(0, contentLength)];
			if (contentLength > 0 && !readFully(input, request.body, 0, contentLength)) {
				return null;
			}
			return request;
		}
	}
}
