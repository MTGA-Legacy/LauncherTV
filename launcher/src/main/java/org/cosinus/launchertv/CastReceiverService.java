/*
 * Simple TV Launcher
 * Copyright 2017 Alexandre Del Bigio
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package org.cosinus.launchertv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.cosinus.launchertv.airplay.AirPlayReceiverService;

/** UPnP/DLNA MediaRenderer kept alive independently from the launcher UI. */
public class CastReceiverService extends Service {
	public static final String ACTION_CAST_COMMAND =
			"com.mtgalegacy.launchertv.action.CAST_COMMAND";
	public static final String ACTION_PLAYER_STATE =
			"com.mtgalegacy.launchertv.action.PLAYER_STATE";
	public static final String EXTRA_COMMAND = "command";
	public static final String EXTRA_URL = "url";
	public static final String EXTRA_HEADERS = "headers";
	public static final String EXTRA_SEEK_SECONDS = "seek_seconds";
	public static final String EXTRA_START_POSITION_SECONDS = "start_position_seconds";
	public static final String EXTRA_VOLUME = "volume";
	public static final String EXTRA_STATE = "state";
	public static final String EXTRA_POSITION_MS = "position_ms";
	public static final String EXTRA_DURATION_MS = "duration_ms";
	public static final String EXTRA_COMPLETED = "completed";

	public static final String COMMAND_PLAY = "play";
	public static final String COMMAND_PAUSE = "pause";
	public static final String COMMAND_STOP = "stop";
	public static final String COMMAND_SEEK = "seek";
	public static final String COMMAND_VOLUME = "volume";

	private static final int SSDP_PORT = 1900;
	private static final String SSDP_GROUP = "239.255.255.250";
	private static final String DEVICE_UUID = "uuid:mtga-launchertv-6d5b5f7d-8b34-4f54-9b42-19c8b1f4c1a9";
	private static final String DIAL_SERVICE = "urn:dial-multiscreen-org:service:dial:1";
	private static final String DIAL_APP_NAME = "MTGALauncherTV";
	private static final String FRIENDLY_NAME = "MTGA LauncherTV Cast";
	private static final String NOTIFICATION_CHANNEL = "cast_service";
	private static final int NOTIFICATION_ID = 1984;
	private static final Charset UTF8 = Charset.forName("UTF-8");

	private final Object stateLock = new Object();
	private volatile boolean running;
	private ServerSocket serverSocket;
	private volatile int httpPort;
	private Thread serverThread;
	private Thread ssdpThread;
	private Thread eventThread;
	private LelinkReceiver lelinkReceiver;
	private WifiManager.MulticastLock multicastLock;
	private String currentUri = "";
	private String currentLelinkUrlId = "";
	private HashMap<String, String> currentHeaders = new HashMap<String, String>();
	private String currentUriMetaData = "";
	private String nextUri = "";
	private HashMap<String, String> nextHeaders = new HashMap<String, String>();
	private String nextUriMetaData = "";
	private String transportState = "STOPPED";
	private long positionMs;
	private long durationMs;
	private long positionAnchorMs;
	private int volume = 50;
	private final List<EventSubscription> eventSubscriptions = new ArrayList<EventSubscription>();
	private volatile boolean dialAppRunning;
	private volatile String dialAdditionalData = "";

	@Override
	public void onCreate() {
		super.onCreate();
		startForegroundCompat();
		startAirPlayReceiver();
		startLelinkReceiver();
		acquireMulticastLock();
		startServers();
		startEventNotifier();
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		if (intent != null && ACTION_PLAYER_STATE.equals(intent.getAction())) {
			updatePlayerState(intent);
		}
		return START_STICKY;
	}

	@Override
	public void onDestroy() {
		running = false;
		if (serverSocket != null) {
			try {
				serverSocket.close();
			} catch (IOException ignored) {
				// The server is already stopping.
			}
		}
		if (eventThread != null) {
			eventThread.interrupt();
		}
		if (lelinkReceiver != null) {
			lelinkReceiver.stop();
			lelinkReceiver = null;
		}
		if (multicastLock != null && multicastLock.isHeld()) {
			multicastLock.release();
		}
		super.onDestroy();
	}

	@Override
	public IBinder onBind(Intent intent) {
		return null;
	}

	private void startForegroundCompat() {
		if (Build.VERSION.SDK_INT >= 26) {
			NotificationChannel channel = new NotificationChannel(
					NOTIFICATION_CHANNEL, FRIENDLY_NAME, NotificationManager.IMPORTANCE_LOW);
			NotificationManager manager = (NotificationManager) getSystemService(
					Context.NOTIFICATION_SERVICE);
			if (manager != null) {
				manager.createNotificationChannel(channel);
			}
		}
		Intent launcherIntent = new Intent(this, Launcher.class);
		int pendingIntentFlags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
		PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, launcherIntent,
				pendingIntentFlags);
		Notification.Builder builder = new Notification.Builder(this)
				.setSmallIcon(android.R.drawable.ic_media_play)
				.setContentTitle(FRIENDLY_NAME)
				.setContentText("投屏服务正在后台运行")
				.setOngoing(true)
				.setContentIntent(pendingIntent);
		if (Build.VERSION.SDK_INT >= 26) {
			builder.setChannelId(NOTIFICATION_CHANNEL);
		}
		startForeground(NOTIFICATION_ID, builder.build());
	}

	private void acquireMulticastLock() {
		try {
			WifiManager manager = (WifiManager) getApplicationContext().getSystemService(
					Context.WIFI_SERVICE);
			if (manager != null) {
				multicastLock = manager.createMulticastLock("mtga-launchertv-ssdp");
				multicastLock.setReferenceCounted(false);
				multicastLock.acquire();
			}
		} catch (RuntimeException ignored) {
			// Some TV firmware does not expose multicast locks.
		}
	}

	private void startAirPlayReceiver() {
		try {
			Intent intent = new Intent(this, AirPlayReceiverService.class);
			if (Build.VERSION.SDK_INT >= 26) {
				startForegroundService(intent);
			} else {
				startService(intent);
			}
		} catch (RuntimeException exception) {
			logError("Unable to start AirPlay receiver", exception);
		}
	}

	private void startLelinkReceiver() {
		lelinkReceiver = new LelinkReceiver(localAddress(), new LelinkReceiver.Callback() {
			@Override
			public void onPlay(String url, String urlId, long startSeconds, HashMap<String, String> headers) {
				if (url == null || url.length() == 0) {
					return;
				}
				synchronized (stateLock) {
					currentUri = url;
					currentLelinkUrlId = urlId == null || urlId.length() == 0 ? url : urlId;
					currentHeaders = headers == null
							? new HashMap<String, String>() : new HashMap<String, String>(headers);
					positionMs = startSeconds * 1000L;
					durationMs = 0;
					transportState = "PLAYING";
					positionAnchorMs = System.currentTimeMillis();
				}
				startPlaybackActivity(startSeconds, headers);
				notifyEventChange("AVTransport");
			}

			@Override
			public void onPause() {
				setTransportState("PAUSED");
				broadcastCommand(COMMAND_PAUSE, 0);
			}

			@Override
			public void onResume() {
				setTransportState("PLAYING");
				broadcastCommand(COMMAND_PLAY, 0);
			}

			@Override
			public void onStop() {
				setTransportState("STOPPED");
				broadcastCommand(COMMAND_STOP, 0);
			}

			@Override
			public void onSeek(long seconds) {
				synchronized (stateLock) {
					positionMs = seconds * 1000L;
					positionAnchorMs = System.currentTimeMillis();
				}
				broadcastCommand(COMMAND_SEEK, seconds);
				notifyEventChange("AVTransport");
			}

			@Override
			public void onVolume(int requestedVolume) {
				volume = Math.max(0, Math.min(100, requestedVolume));
				broadcastVolumeCommand(volume);
				notifyEventChange("RenderingControl");
			}

				@Override
				public int getVolume() {
					return volume;
				}

				@Override
				public String getPlaybackInfo() {
					long position;
					long duration;
					String state;
					int currentVolume;
					synchronized (stateLock) {
						position = getPositionMsLocked();
						duration = durationMs;
						state = transportState;
						currentVolume = volume;
					}
					return "duration: " + formatTime(duration) + "\r\n"
							+ "position: " + formatTime(position) + "\r\n"
							+ "state: " + state.toLowerCase(Locale.US) + "\r\n"
							+ "volume: " + currentVolume + "\r\n";
				}

				@Override
				public String getReverseEvent() {
					long position;
					long duration;
					String state;
					String urlId;
					synchronized (stateLock) {
						position = getPositionMsLocked() / 1000L;
						duration = durationMs / 1000L;
						state = transportState.toLowerCase(Locale.US);
						urlId = currentLelinkUrlId;
					}
					return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
							+ "<plist version=\"1.0\"><dict>"
							+ "<key>state</key><string>" + state + "</string>"
							+ "<key>urlID</key><string>" + escapeXml(urlId) + "</string>"
							+ "<key>Duration</key><integer>" + duration + "</integer>"
							+ "<key>Position</key><integer>" + position + "</integer>"
							+ "</dict></plist>\n";
				}

			@Override
			public void onMirrorConfig(byte[] sps, byte[] pps, int width, int height) {
				AirPlayReceiverService receiver = AirPlayReceiverService.instance();
				if (receiver != null) {
					receiver.acceptLelinkMirrorConfig(sps, pps, width, height);
				}
			}

			@Override
			public void onMirrorFrame(byte[] frame, boolean keyFrame, int width, int height) {
				AirPlayReceiverService receiver = AirPlayReceiverService.instance();
				if (receiver != null) {
					receiver.acceptLelinkMirrorFrame(frame, keyFrame, width, height);
				}
			}

			@Override
			public void onMirrorAudioStarted(int sampleRate, int samplesPerFrame) {
				AirPlayReceiverService receiver = AirPlayReceiverService.instance();
				if (receiver != null) {
					receiver.acceptLelinkMirrorAudioStarted(sampleRate, samplesPerFrame);
				}
			}

			@Override
			public void onMirrorAudioFrame(byte[] frame) {
				AirPlayReceiverService receiver = AirPlayReceiverService.instance();
				if (receiver != null) {
					receiver.acceptLelinkMirrorAudioFrame(frame);
				}
			}

			@Override
			public void onMirrorAudioStopped() {
				AirPlayReceiverService receiver = AirPlayReceiverService.instance();
				if (receiver != null) {
					receiver.acceptLelinkMirrorAudioStopped();
				}
			}

			@Override
			public void onMirrorStopped() {
				AirPlayReceiverService receiver = AirPlayReceiverService.instance();
				if (receiver != null) {
					receiver.acceptLelinkMirrorStopped();
				}
			}
		});
		lelinkReceiver.start();
	}

	private void startServers() {
		running = true;
		try {
			// Let the system choose an available port so the built-in renderer can
			// coexist with a vendor renderer that already owns a fixed HTTP port.
			serverSocket = new ServerSocket();
			serverSocket.setReuseAddress(true);
			serverSocket.bind(new InetSocketAddress(0));
			httpPort = serverSocket.getLocalPort();
		} catch (IOException exception) {
			running = false;
			logError("Unable to bind cast HTTP server", exception);
			return;
		}
		serverThread = new Thread(new Runnable() {
			@Override
			public void run() {
				runHttpServer();
			}
		}, "mtga-cast-http");
		serverThread.start();
		ssdpThread = new Thread(new Runnable() {
			@Override
			public void run() {
				runSsdpServer();
			}
		}, "mtga-cast-ssdp");
		ssdpThread.start();
	}

	private void startEventNotifier() {
		eventThread = new Thread(new Runnable() {
			@Override
			public void run() {
				while (running) {
					try {
						Thread.sleep(5000);
					} catch (InterruptedException exception) {
						Thread.currentThread().interrupt();
						return;
					}
					boolean playing;
					synchronized (stateLock) {
						playing = "PLAYING".equals(transportState);
					}
					if (playing) {
						notifyEventChange("AVTransport");
					}
				}
			}
		}, "mtga-gena-position");
		eventThread.start();
	}

	private void runHttpServer() {
		ServerSocket socket = serverSocket;
		if (socket == null) {
			return;
		}
		while (running) {
			try {
				new HttpRequest(socket.accept()).start();
			} catch (IOException exception) {
				if (running) {
					logError("HTTP accept failed", exception);
				}
			}
		}
	}

	private void runSsdpServer() {
		MulticastSocket socket = null;
		try {
			InetAddress group = InetAddress.getByName(SSDP_GROUP);
			socket = new MulticastSocket(null);
			socket.setReuseAddress(true);
			socket.bind(new InetSocketAddress(SSDP_PORT));
			socket.setSoTimeout(1000);
			socket.joinGroup(group);
			sendSsdpAnnouncements(socket, "ssdp:alive");
			long nextAnnouncement = System.currentTimeMillis() + 900000L;
			byte[] buffer = new byte[4096];
			while (running) {
				if (System.currentTimeMillis() >= nextAnnouncement) {
					sendSsdpAnnouncements(socket, "ssdp:alive");
					nextAnnouncement = System.currentTimeMillis() + 900000L;
				}
				try {
					DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
					socket.receive(packet);
					String request = new String(packet.getData(), packet.getOffset(),
							packet.getLength(), Charset.forName("US-ASCII"));
					if (request.toUpperCase(Locale.US).startsWith("M-SEARCH")) {
						sendSearchResponse(socket, packet, request);
					}
				} catch (SocketTimeoutException ignored) {
					// Check the running flag once per second.
				}
			}
		} catch (IOException exception) {
			if (running) {
				logError("SSDP server failed", exception);
			}
		} finally {
			if (socket != null) {
				if (!running) {
					try {
						sendSsdpAnnouncements(socket, "ssdp:byebye");
					} catch (IOException ignored) {
						// The network may already be unavailable while the service stops.
					}
				}
				socket.close();
			}
		}
	}

	private void sendSsdpAnnouncements(MulticastSocket socket, String notification) throws IOException {
		String address = localAddress();
		String location = "http://" + address + ":" + httpPort + "/device.xml";
		sendSsdpAnnouncement(socket, notification, "upnp:rootdevice",
				DEVICE_UUID + "::upnp:rootdevice", location, false);
		sendSsdpAnnouncement(socket, notification, DEVICE_UUID, DEVICE_UUID, location, false);
		sendSsdpAnnouncement(socket, notification,
				"urn:schemas-upnp-org:device:MediaRenderer:1",
				DEVICE_UUID + "::urn:schemas-upnp-org:device:MediaRenderer:1", location, false);
		sendSsdpAnnouncement(socket, notification,
				"urn:schemas-upnp-org:service:AVTransport:1",
				DEVICE_UUID + "::urn:schemas-upnp-org:service:AVTransport:1", location, false);
		sendSsdpAnnouncement(socket, notification,
				"urn:schemas-upnp-org:service:RenderingControl:1",
				DEVICE_UUID + "::urn:schemas-upnp-org:service:RenderingControl:1", location, false);
		sendSsdpAnnouncement(socket, notification,
				"urn:schemas-upnp-org:service:ConnectionManager:1",
				DEVICE_UUID + "::urn:schemas-upnp-org:service:ConnectionManager:1", location, false);
		sendSsdpAnnouncement(socket, notification, DIAL_SERVICE,
				DEVICE_UUID + "::" + DIAL_SERVICE,
				"http://" + address + ":" + httpPort + "/dial/device.xml", true);
	}

	private void sendSsdpAnnouncement(MulticastSocket socket, String notification, String target,
			String usn, String location, boolean dial) throws IOException {
		String address = localAddress();
		String message = "NOTIFY * HTTP/1.1\r\n"
				+ "HOST: " + SSDP_GROUP + ":" + SSDP_PORT + "\r\n"
				+ "CACHE-CONTROL: max-age=1800\r\n"
				+ "LOCATION: " + location + "\r\n"
				+ "NT: " + target + "\r\n"
				+ "NTS: " + notification + "\r\n"
				+ "SERVER: MTGA-LauncherTV/1.0 UPnP/1.0\r\n"
				+ (dial ? "APPLICATION-URL: http://" + address + ":" + httpPort + "/apps/\r\n" : "")
				+ "USN: " + usn + "\r\n\r\n";
		byte[] bytes = message.getBytes(Charset.forName("US-ASCII"));
		socket.send(new DatagramPacket(bytes, bytes.length,
				InetAddress.getByName(SSDP_GROUP), SSDP_PORT));
	}

	private void sendSearchResponse(MulticastSocket socket, DatagramPacket request, String text)
			throws IOException {
		String searchTarget = headerValue(text, "ST");
		if (searchTarget.length() == 0) {
			searchTarget = "ssdp:all";
		}
		String lower = searchTarget.toLowerCase(Locale.US);
		boolean dial = DIAL_SERVICE.equalsIgnoreCase(searchTarget);
		if (!"ssdp:all".equals(lower)
				&& !"upnp:rootdevice".equals(lower)
				&& !DEVICE_UUID.equalsIgnoreCase(searchTarget)
				&& !isUpnpSearchTarget(lower) && !dial) {
			return;
		}
		String address = localAddress();
		String location = "http://" + address + ":" + httpPort
				+ (dial ? "/dial/device.xml" : "/device.xml");
		String usn = DEVICE_UUID + "::" + searchTarget;
		if (DEVICE_UUID.equalsIgnoreCase(searchTarget)) {
			usn = DEVICE_UUID;
		} else if ("ssdp:all".equals(lower)) {
			usn = DEVICE_UUID + "::upnp:rootdevice";
		}
		String response = "HTTP/1.1 200 OK\r\n"
				+ "CACHE-CONTROL: max-age=1800\r\n"
				+ "DATE: " + new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US)
				.format(new Date()) + "\r\n"
				+ "EXT:\r\n"
				+ "LOCATION: " + location + "\r\n"
				+ "SERVER: MTGA-LauncherTV/1.0 UPnP/1.0\r\n"
				+ "ST: " + searchTarget + "\r\n"
				+ (dial ? "Application-URL: http://" + address + ":" + httpPort + "/apps/\r\n" : "")
				+ "USN: " + usn + "\r\n\r\n";
		byte[] bytes = response.getBytes(Charset.forName("US-ASCII"));
		DatagramPacket reply = new DatagramPacket(bytes, bytes.length,
				request.getAddress(), request.getPort());
		socket.send(reply);
		if ("ssdp:all".equals(lower)) {
			sendDialSearchResponse(socket, request);
		}
	}

	private boolean isUpnpSearchTarget(String searchTarget) {
		return searchTarget.contains("mediarenderer")
				|| searchTarget.contains("avtransport")
				|| searchTarget.contains("renderingcontrol")
				|| searchTarget.contains("connectionmanager");
	}

	private void sendDialSearchResponse(MulticastSocket socket, DatagramPacket request)
			throws IOException {
		String address = localAddress();
		String response = "HTTP/1.1 200 OK\r\n"
				+ "CACHE-CONTROL: max-age=1800\r\n"
				+ "DATE: " + new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US)
				.format(new Date()) + "\r\n"
				+ "EXT:\r\n"
				+ "LOCATION: http://" + address + ":" + httpPort + "/dial/device.xml\r\n"
				+ "APPLICATION-URL: http://" + address + ":" + httpPort + "/apps/\r\n"
				+ "SERVER: MTGA-LauncherTV/1.0 UPnP/1.0 DIAL/1.0\r\n"
				+ "ST: " + DIAL_SERVICE + "\r\n"
				+ "USN: " + DEVICE_UUID + "::" + DIAL_SERVICE + "\r\n\r\n";
		byte[] bytes = response.getBytes(Charset.forName("US-ASCII"));
		socket.send(new DatagramPacket(bytes, bytes.length, request.getAddress(), request.getPort()));
	}

	private String handleGet(String path) {
		if ("/dial/device.xml".equals(path)) {
			return dialDeviceDescription();
		}
		if (("/apps/" + DIAL_APP_NAME).equals(path)) {
			return dialApplicationStatus();
		}
		if ("/device.xml".equals(path)) {
			return deviceDescription();
		}
		if ("/AVTransport.xml".equals(path)) {
			return scpd("AVTransport");
		}
		if ("/ConnectionManager.xml".equals(path)) {
			return scpd("ConnectionManager");
		}
		if ("/RenderingControl.xml".equals(path)) {
			return scpd("RenderingControl");
		}
		return null;
	}

	private String handleDial(String method, String path, String body) {
		if (!("/apps/" + DIAL_APP_NAME).equals(path)) {
			return null;
		}
		if ("GET".equalsIgnoreCase(method)) {
			return dialApplicationStatus();
		}
		if ("POST".equalsIgnoreCase(method)) {
			dialAppRunning = true;
			dialAdditionalData = body == null ? "" : body;
			try {
				Intent intent = new Intent(this, Launcher.class)
						.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
				startActivity(intent);
			} catch (RuntimeException exception) {
				logError("Unable to open DIAL launcher", exception);
			}
			return dialApplicationStatus();
		}
		if ("DELETE".equalsIgnoreCase(method)) {
			dialAppRunning = false;
			dialAdditionalData = "";
			broadcastCommand(COMMAND_STOP, 0);
			return "";
		}
		return null;
	}

	private String dialDeviceDescription() {
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
				+ "<root xmlns=\"urn:dial-multiscreen-org:schemas:dial\"><device>"
				+ "<friendlyName>" + FRIENDLY_NAME + "</friendlyName>"
				+ "<manufacturer>MTGA-Legacy</manufacturer><modelName>LauncherTV</modelName>"
				+ "<UDN>" + DEVICE_UUID + "</UDN></device></root>";
	}

	private String dialApplicationStatus() {
		String state = dialAppRunning ? "running" : "stopped";
		String additionalData = dialAdditionalData;
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
				+ "<service xmlns=\"urn:dial-multiscreen-org:schemas:dial\">"
				+ "<name>" + DIAL_APP_NAME + "</name><state>" + state + "</state>"
				+ (additionalData.length() == 0 ? ""
						: "<additionalData>" + escapeXml(additionalData) + "</additionalData>")
				+ "<link rel=\"run\" href=\"/apps/" + DIAL_APP_NAME + "\"/></service>";
	}

	private String handleSoap(String path, String soapAction, String body) {
		String action = soapAction;
		int hash = action.indexOf('#');
		if (hash >= 0) {
			action = action.substring(hash + 1);
		}
		action = action.replace("\"", "").trim();
		if (action.length() == 0) {
			action = xmlAction(body);
		}
		if (path.indexOf("AVTransport") >= 0) {
			handleAvTransport(action, body);
			return soapResponse("AVTransport", action, "");
		}
		if (path.indexOf("RenderingControl") >= 0) {
			String response = handleRenderingControl(action, body);
			return soapResponse("RenderingControl", action, response);
		}
		return soapResponse("ConnectionManager", action, handleConnectionManager(action));
	}

	private void handleAvTransport(String action, String body) {
		if ("SetAVTransportURI".equals(action)) {
			String metadata = unescape(xmlTag(body, "CurrentURIMetaData"));
			DlnaMedia media = parseDlnaMedia(unescape(xmlTag(body, "CurrentURI")), metadata);
			synchronized (stateLock) {
				currentUri = media.uri;
				currentHeaders = media.headers;
				currentUriMetaData = metadata;
				nextUri = "";
				nextHeaders = new HashMap<String, String>();
				nextUriMetaData = "";
				positionMs = 0;
				durationMs = 0;
				positionAnchorMs = System.currentTimeMillis();
				transportState = "STOPPED";
			}
			notifyEventChange("AVTransport");
			return;
		}
		if ("SetNextAVTransportURI".equals(action)) {
			String metadata = unescape(xmlTag(body, "NextURIMetaData"));
			DlnaMedia media = parseDlnaMedia(unescape(xmlTag(body, "NextURI")), metadata);
			synchronized (stateLock) {
				nextUri = media.uri;
				nextHeaders = media.headers;
				nextUriMetaData = metadata;
			}
			notifyEventChange("AVTransport");
			return;
		}
		if ("Play".equals(action)) {
			synchronized (stateLock) {
				transportState = "PLAYING";
				positionAnchorMs = System.currentTimeMillis();
			}
			broadcastCommand(COMMAND_PLAY, 0);
			startPlaybackActivity();
			notifyEventChange("AVTransport");
			return;
		}
		if ("Pause".equals(action)) {
			setTransportState("PAUSED");
			broadcastCommand(COMMAND_PAUSE, 0);
			notifyEventChange("AVTransport");
			return;
		}
		if ("Stop".equals(action)) {
			setTransportState("STOPPED");
			broadcastCommand(COMMAND_STOP, 0);
			notifyEventChange("AVTransport");
			return;
		}
		if ("Seek".equals(action)) {
			String unit = unescape(xmlTag(body, "Unit")).trim();
			String targetText = unescape(xmlTag(body, "Target"));
			if (unit.length() == 0) {
				unit = "REL_TIME";
			}
			if (!("REL_TIME".equalsIgnoreCase(unit) || "ABS_TIME".equalsIgnoreCase(unit))) {
				android.util.Log.w("MTGA-Cast", "Unsupported DLNA Seek unit: " + unit);
				return;
			}
			long target = parseTime(targetText);
			synchronized (stateLock) {
				positionMs = Math.max(0L, durationMs > 0L ? Math.min(durationMs, target) : target);
				positionAnchorMs = System.currentTimeMillis();
			}
			broadcastCommand(COMMAND_SEEK, Math.max(0L, target / 1000));
			notifyEventChange("AVTransport");
		}
	}

	private String handleRenderingControl(String action, String body) {
		if ("SetVolume".equals(action)) {
			int desiredVolume = volume;
			try {
				desiredVolume = Math.max(0, Math.min(100, Integer.parseInt(xmlTag(body, "DesiredVolume"))));
			} catch (NumberFormatException ignored) {
				// Keep the last valid volume.
			}
			volume = desiredVolume;
			broadcastVolumeCommand(desiredVolume);
			notifyEventChange("RenderingControl");
			return "";
		}
		if ("GetVolume".equals(action)) {
			return "<CurrentVolume>" + volume + "</CurrentVolume>";
		}
		return "";
	}

	private String handleConnectionManager(String action) {
		if ("GetProtocolInfo".equals(action)) {
			return "<Source></Source><Sink>http-get:*:video/*:*\nhttp-get:*:audio/*:*</Sink>";
		}
		if ("GetCurrentConnectionIDs".equals(action)) {
			return "<ConnectionIDs>0</ConnectionIDs>";
		}
		if ("GetCurrentConnectionInfo".equals(action)) {
			String status;
			synchronized (stateLock) {
				status = currentUri.length() == 0 ? "Unknown" : "OK";
			}
			return "<RcsID>0</RcsID><AVTransportID>0</AVTransportID>"
					+ "<ProtocolInfo></ProtocolInfo><PeerConnectionManager></PeerConnectionManager>"
					+ "<PeerConnectionID>-1</PeerConnectionID><Direction>Input</Direction>"
					+ "<Status>" + status + "</Status>";
		}
		if ("PrepareForConnection".equals(action)) {
			return "<ConnectionID>0</ConnectionID><AVTransportID>0</AVTransportID><RcsID>0</RcsID>";
		}
		if ("ConnectionComplete".equals(action)) {
			return "";
		}
		return "";
	}

	private void startPlaybackActivity() {
		startPlaybackActivity(0, null);
	}

	private void startPlaybackActivity(long startSeconds) {
		startPlaybackActivity(startSeconds, null);
	}

	private void startPlaybackActivity(long startSeconds, HashMap<String, String> requestedHeaders) {
		String uri;
		int currentVolume;
		HashMap<String, String> headers;
		synchronized (stateLock) {
			uri = currentUri;
			currentVolume = volume;
			headers = requestedHeaders == null
					? new HashMap<String, String>(currentHeaders)
					: new HashMap<String, String>(requestedHeaders);
		}
		if (uri.length() == 0) {
			return;
		}
		try {
			Intent intent = new Intent(this, CastPlaybackActivity.class)
					.putExtra(EXTRA_URL, uri)
					.putExtra(EXTRA_HEADERS, headers)
					.putExtra(EXTRA_VOLUME, currentVolume)
					.putExtra(EXTRA_START_POSITION_SECONDS, startSeconds)
					.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
			startActivity(intent);
		} catch (RuntimeException exception) {
			logError("Unable to open cast player", exception);
		}
	}

	private void broadcastCommand(String command, long seekSeconds) {
		Intent intent = new Intent(ACTION_CAST_COMMAND)
				.setPackage(getPackageName())
				.putExtra(EXTRA_COMMAND, command)
				.putExtra(EXTRA_URL, currentUri)
				.putExtra(EXTRA_SEEK_SECONDS, seekSeconds);
		sendBroadcast(intent);
	}

	private void broadcastVolumeCommand(int desiredVolume) {
		Intent intent = new Intent(ACTION_CAST_COMMAND)
				.setPackage(getPackageName())
				.putExtra(EXTRA_COMMAND, COMMAND_VOLUME)
				.putExtra(EXTRA_VOLUME, desiredVolume);
		sendBroadcast(intent);
	}

	private void updatePlayerState(Intent intent) {
		String state = intent.getStringExtra(EXTRA_STATE);
		if (state == null) {
			return;
		}
		boolean completed = intent.getBooleanExtra(EXTRA_COMPLETED, false);
		boolean startNext = false;
		synchronized (stateLock) {
			if (completed && "STOPPED".equals(state) && nextUri.length() > 0) {
				currentUri = nextUri;
				currentHeaders = nextHeaders;
				currentUriMetaData = nextUriMetaData;
				nextUri = "";
				nextHeaders = new HashMap<String, String>();
				nextUriMetaData = "";
				positionMs = 0;
				durationMs = 0;
				transportState = "PLAYING";
				positionAnchorMs = System.currentTimeMillis();
				startNext = true;
			} else {
				transportState = state;
				positionMs = intent.getLongExtra(EXTRA_POSITION_MS, positionMs);
				durationMs = intent.getLongExtra(EXTRA_DURATION_MS, durationMs);
				positionAnchorMs = System.currentTimeMillis();
			}
		}
		notifyEventChange("AVTransport");
		if (startNext) {
			startPlaybackActivity();
		}
	}

	private void setTransportState(String state) {
		synchronized (stateLock) {
			positionMs = getPositionMsLocked();
			transportState = state;
			positionAnchorMs = System.currentTimeMillis();
			if ("STOPPED".equals(state)) {
				positionMs = 0;
			}
		}
	}

	private HttpResponse handleSubscribe(String path, Map<String, String> headers) {
		if (!path.endsWith("/events")) {
			return HttpResponse.notFound();
		}
		String service = path.indexOf("RenderingControl") >= 0 ? "RenderingControl"
				: path.indexOf("ConnectionManager") >= 0 ? "ConnectionManager" : "AVTransport";
		String sid = headers.get("sid");
		String callback = headers.get("callback");
		String notificationType = headers.get("nt");
		String timeout = headers.get("timeout");
		long expiration = System.currentTimeMillis() + parseTimeout(timeout);
		EventSubscription subscription = null;
		boolean newSubscription = false;
		synchronized (stateLock) {
			if (sid != null && sid.length() > 0) {
				// UPnP renewal uses SID and TIMEOUT only. CALLBACK/NT together
				// with SID is an invalid mixed request.
				if ((callback != null && callback.length() > 0)
						|| (notificationType != null && notificationType.length() > 0)) {
					return HttpResponse.error(400, "Bad Request");
				}
				for (EventSubscription item : eventSubscriptions) {
					if (sid.equals(item.sid)) {
						subscription = item;
						break;
					}
				}
				if (subscription == null) {
					return HttpResponse.error(412, "Precondition Failed");
				}
				subscription.expiresAt = expiration;
			} else {
				if (callback == null || callback.length() == 0
						|| notificationType == null
						|| !"upnp:event".equalsIgnoreCase(notificationType)) {
					return HttpResponse.error(400, "Bad Request");
				}
				subscription = EventSubscription.create(callback, expiration, service);
				eventSubscriptions.add(subscription);
				newSubscription = true;
			}
		}
		if (newSubscription) {
			final EventSubscription initial = subscription;
			new Thread(new Runnable() {
				@Override
				public void run() {
					sendEvent(initial);
				}
			}, "mtga-gena-initial").start();
		}
		long timeoutSeconds = Math.max(1L,
				(subscription.expiresAt - System.currentTimeMillis()) / 1000L);
		return HttpResponse.empty(200, "OK")
				.header("SID", subscription.sid)
				.header("TIMEOUT", "Second-" + timeoutSeconds);
	}

	private HttpResponse handleUnsubscribe(Map<String, String> headers) {
		String sid = headers.get("sid");
		if (sid == null || sid.length() == 0) {
			return HttpResponse.error(400, "Bad Request");
		}
		synchronized (stateLock) {
			Iterator<EventSubscription> iterator = eventSubscriptions.iterator();
			while (iterator.hasNext()) {
				if (sid.equals(iterator.next().sid)) {
					iterator.remove();
					return HttpResponse.empty(200, "OK");
				}
			}
		}
		return HttpResponse.error(412, "Precondition Failed");
	}

	private long parseTimeout(String value) {
		if (value == null || value.length() == 0 || value.toUpperCase(Locale.US).contains("INFINITE")) {
			return 1800 * 1000L;
		}
		Matcher matcher = Pattern.compile("(\\d+)").matcher(value);
		if (matcher.find()) {
			try {
				long seconds = Long.parseLong(matcher.group(1));
				return Math.max(1, Math.min(86400, seconds)) * 1000L;
			} catch (NumberFormatException ignored) {
				// Use the standard default below.
			}
		}
		return 1800 * 1000L;
	}

	private void notifyEventChange(final String service) {
		final List<EventSubscription> snapshot = new ArrayList<EventSubscription>();
		long now = System.currentTimeMillis();
		synchronized (stateLock) {
			Iterator<EventSubscription> iterator = eventSubscriptions.iterator();
			while (iterator.hasNext()) {
				EventSubscription subscription = iterator.next();
				if (subscription.expiresAt <= now) {
					iterator.remove();
				} else if (service.equals(subscription.service)) {
					snapshot.add(subscription);
				}
			}
		}
		for (final EventSubscription subscription : snapshot) {
			new Thread(new Runnable() {
				@Override
				public void run() {
					sendEvent(subscription);
				}
			}, "mtga-gena-notify").start();
		}
	}

	private void sendEvent(EventSubscription subscription) {
		if (subscription == null || subscription.expiresAt <= System.currentTimeMillis()) {
			return;
		}
		String state;
		long position;
		long duration;
		String uri;
		String uriMetaData;
		String queuedUri;
		int currentVolume;
		synchronized (stateLock) {
			state = transportState;
			position = getPositionMsLocked();
			duration = durationMs;
			uri = currentUri;
			uriMetaData = currentUriMetaData;
			queuedUri = nextUri;
			currentVolume = volume;
		}
		String event = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\">"
				+ "<InstanceID val=\"0\" TransportState=\"" + escapeXml(state)
				+ "\" CurrentTrackURI=\"" + escapeXml(uri) + "\""
				+ " CurrentTrackMetaData=\"" + escapeXml(uriMetaData) + "\""
				+ " CurrentTrackDuration=\"" + formatTime(duration) + "\""
				+ " NextTrackURI=\"" + escapeXml(queuedUri) + "\""
				+ " RelativeTimePosition=\"" + formatTime(position) + "\""
				+ " TrackDuration=\"" + formatTime(duration) + "\"/></Event>";
		String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
				+ "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">";
		if ("RenderingControl".equals(subscription.service)) {
			String renderingEvent = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\">"
					+ "<InstanceID val=\"0\" Volume=\"" + currentVolume
					+ "\" channel=\"Master\"/></Event>";
			body += "<e:property><LastChange xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\">"
					+ escapeXml(renderingEvent) + "</LastChange></e:property></e:propertyset>";
		} else if ("AVTransport".equals(subscription.service)) {
			body += "<e:property><LastChange xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\">"
					+ escapeXml(event) + "</LastChange></e:property></e:propertyset>";
		} else {
			String source = "";
			String sink = "http-get:*:video/*:*\\nhttp-get:*:audio/*:*";
			body += "<e:property><SourceProtocolInfo>"
					+ escapeXml(source) + "</SourceProtocolInfo></e:property>"
					+ "<e:property><SinkProtocolInfo>" + escapeXml(sink)
					+ "</SinkProtocolInfo></e:property><e:property>"
					+ "<CurrentConnectionIDs>0</CurrentConnectionIDs>"
					+ "</e:property></e:propertyset>";
		}
		Socket socket = new Socket();
		try {
			socket.connect(new InetSocketAddress(subscription.host, subscription.port), 1500);
			BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
			byte[] bytes = body.getBytes(UTF8);
			String request = "NOTIFY " + subscription.path + " HTTP/1.1\r\n"
					+ "HOST: " + subscription.host + ":" + subscription.port + "\r\n"
					+ "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n"
					+ "CONTENT-LENGTH: " + bytes.length + "\r\n"
					+ "NT: upnp:event\r\nNTS: upnp:propchange\r\n";
			int sequence;
			synchronized (subscription) {
				sequence = subscription.sequence++;
			}
			request += "SID: " + subscription.sid + "\r\nSEQ: " + sequence + "\r\n\r\n";
			output.write(request.getBytes(Charset.forName("US-ASCII")));
			output.write(bytes);
			output.flush();
		} catch (IOException exception) {
			android.util.Log.w("MTGA-Cast", "GENA callback failed: " + subscription.host, exception);
			removeEventSubscription(subscription);
		} finally {
			try {
				socket.close();
			} catch (IOException ignored) {
				// Callback socket is already closed.
			}
		}
	}

	private void removeEventSubscription(EventSubscription subscription) {
		if (subscription == null) {
			return;
		}
		synchronized (stateLock) {
			eventSubscriptions.remove(subscription);
		}
	}

	private static String escapeXml(String value) {
		if (value == null) {
			return "";
		}
		return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
				.replace("\"", "&quot;").replace("'", "&apos;");
	}

	private long getPositionMsLocked() {
		if ("PLAYING".equals(transportState)) {
			return Math.max(0, positionMs + System.currentTimeMillis() - positionAnchorMs);
		}
		return Math.max(0, positionMs);
	}

	private String deviceDescription() {
		String base = "http://" + localAddress() + ":" + httpPort;
		return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
				+ "<root xmlns=\"urn:schemas-upnp-org:device-1-0\"><specVersion>"
				+ "<major>1</major><minor>0</minor></specVersion><device>"
				+ "<deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>"
				+ "<friendlyName>" + FRIENDLY_NAME + "</friendlyName>"
				+ "<manufacturer>MTGA-Legacy</manufacturer><modelName>LauncherTV</modelName>"
				+ "<UDN>" + DEVICE_UUID + "</UDN><serviceList>"
				+ serviceDescription("urn:schemas-upnp-org:service:AVTransport:1", base + "/AVTransport.xml", base + "/AVTransport/control")
				+ serviceDescription("urn:schemas-upnp-org:service:ConnectionManager:1", base + "/ConnectionManager.xml", base + "/ConnectionManager/control")
				+ serviceDescription("urn:schemas-upnp-org:service:RenderingControl:1", base + "/RenderingControl.xml", base + "/RenderingControl/control")
				+ "</serviceList></device></root>";
	}

	private String serviceDescription(String type, String scpd, String control) {
		String serviceId = type.contains("AVTransport") ? "AVTransport"
				: type.contains("RenderingControl") ? "RenderingControl" : "ConnectionManager";
		return "<service><serviceType>" + type + "</serviceType>"
				+ "<serviceId>urn:upnp-org:serviceId:" + serviceId + "</serviceId>"
				+ "<SCPDURL>" + scpd + "</SCPDURL><controlURL>" + control
				+ "</controlURL><eventSubURL>/" + serviceId + "/events</eventSubURL></service>";
	}

	private String scpd(String service) {
		String actions;
		String stateVariables;
		if ("AVTransport".equals(service)) {
			actions = "<action><name>SetAVTransportURI</name><argumentList>"
					+ "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
					+ "<argument><name>CurrentURI</name><direction>in</direction><relatedStateVariable>AVTransportURI</relatedStateVariable></argument>"
					+ "<argument><name>CurrentURIMetaData</name><direction>in</direction><relatedStateVariable>AVTransportURIMetaData</relatedStateVariable></argument>"
					+ "</argumentList></action>"
					+ simpleAction("Play", "Speed") + simpleAction("Pause", null) + simpleAction("Stop", null)
				+ "<action><name>SetNextAVTransportURI</name><argumentList>"
				+ "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
				+ "<argument><name>NextURI</name><direction>in</direction><relatedStateVariable>AVTransportURI</relatedStateVariable></argument>"
				+ "<argument><name>NextURIMetaData</name><direction>in</direction><relatedStateVariable>AVTransportURIMetaData</relatedStateVariable></argument>"
				+ "</argumentList></action>"
					+ simpleAction("Seek", "Unit|Target") + simpleAction("GetTransportInfo", null)
					+ simpleAction("GetPositionInfo", null) + simpleAction("GetMediaInfo", null)
					+ simpleAction("GetDeviceCapabilities", null) + simpleAction("GetTransportSettings", null)
					+ simpleAction("GetCurrentTransportActions", null);
			stateVariables = commonStateVariables();
		} else if ("RenderingControl".equals(service)) {
			actions = simpleAction("GetVolume", null) + simpleAction("SetVolume", "DesiredVolume");
			stateVariables = commonStateVariables();
		} else {
			actions = connectionManagerActions();
			stateVariables = connectionManagerStateVariables();
		}
		return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
				+ "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major>"
				+ "<minor>0</minor></specVersion><actionList>" + actions + "</actionList>"
				+ "<serviceStateTable>" + stateVariables + "</serviceStateTable></scpd>";
	}

	private String commonStateVariables() {
		return "<stateVariable sendEvents=\"no\" multicast=\"no\">"
				+ "<name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_String</name>"
				+ "<dataType>string</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>AVTransportURI</name>"
				+ "<dataType>uri</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>AVTransportURIMetaData</name>"
				+ "<dataType>string</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"yes\"><name>LastChange</name>"
				+ "<dataType>string</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"yes\"><name>Volume</name>"
				+ "<dataType>ui2</dataType></stateVariable>";
	}

	private String connectionManagerActions() {
		return scpdAction("GetProtocolInfo",
				scpdArgument("Source", "out", "SourceProtocolInfo"),
				scpdArgument("Sink", "out", "SinkProtocolInfo"))
				+ scpdAction("GetCurrentConnectionIDs",
					scpdArgument("ConnectionIDs", "out", "CurrentConnectionIDs"))
				+ scpdAction("GetCurrentConnectionInfo",
					scpdArgument("ConnectionID", "in", "A_ARG_TYPE_ConnectionID"),
					scpdArgument("RcsID", "out", "A_ARG_TYPE_RcsID"),
					scpdArgument("AVTransportID", "out", "A_ARG_TYPE_AVTransportID"),
					scpdArgument("ProtocolInfo", "out", "A_ARG_TYPE_ProtocolInfo"),
					scpdArgument("PeerConnectionManager", "out", "A_ARG_TYPE_ConnectionManager"),
					scpdArgument("PeerConnectionID", "out", "A_ARG_TYPE_ConnectionID"),
					scpdArgument("Direction", "out", "A_ARG_TYPE_Direction"),
					scpdArgument("Status", "out", "A_ARG_TYPE_ConnectionStatus"))
				+ scpdAction("PrepareForConnection",
					scpdArgument("RemoteProtocolInfo", "in", "A_ARG_TYPE_ProtocolInfo"),
					scpdArgument("PeerConnectionManager", "in", "A_ARG_TYPE_ConnectionManager"),
					scpdArgument("PeerConnectionID", "in", "A_ARG_TYPE_ConnectionID"),
					scpdArgument("Direction", "in", "A_ARG_TYPE_Direction"),
					scpdArgument("ConnectionID", "out", "A_ARG_TYPE_ConnectionID"),
					scpdArgument("AVTransportID", "out", "A_ARG_TYPE_AVTransportID"),
					scpdArgument("RcsID", "out", "A_ARG_TYPE_RcsID"))
				+ scpdAction("ConnectionComplete",
					scpdArgument("ConnectionID", "in", "A_ARG_TYPE_ConnectionID"));
	}

	private String scpdAction(String name, String... arguments) {
		StringBuilder result = new StringBuilder("<action><name>").append(name)
				.append("</name><argumentList>");
		for (String argument : arguments) {
			result.append(argument);
		}
		return result.append("</argumentList></action>").toString();
	}

	private String scpdArgument(String name, String direction, String stateVariable) {
		return "<argument><name>" + name + "</name><direction>" + direction + "</direction>"
				+ "<relatedStateVariable>" + stateVariable + "</relatedStateVariable></argument>";
	}

	private String connectionManagerStateVariables() {
		return "<stateVariable sendEvents=\"yes\"><name>SourceProtocolInfo</name>"
				+ "<dataType>string</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"yes\"><name>SinkProtocolInfo</name>"
				+ "<dataType>string</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"yes\"><name>CurrentConnectionIDs</name>"
				+ "<dataType>string</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionStatus</name>"
				+ "<dataType>string</dataType><allowedValueList><allowedValue>OK</allowedValue>"
				+ "<allowedValue>ContentFormatMismatch</allowedValue>"
				+ "<allowedValue>InsufficientBandwidth</allowedValue>"
				+ "<allowedValue>UnreliableChannel</allowedValue><allowedValue>Unknown</allowedValue>"
				+ "</allowedValueList></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionManager</name>"
				+ "<dataType>string</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Direction</name>"
				+ "<dataType>string</dataType><allowedValueList><allowedValue>Input</allowedValue>"
				+ "<allowedValue>Output</allowedValue></allowedValueList></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ProtocolInfo</name>"
				+ "<dataType>string</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionID</name>"
				+ "<dataType>i4</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_AVTransportID</name>"
				+ "<dataType>i4</dataType></stateVariable>"
				+ "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_RcsID</name>"
				+ "<dataType>i4</dataType></stateVariable>";
	}

	private String simpleAction(String name, String argument) {
		String arguments = "";
		if (argument != null) {
			String[] values = argument.split("\\|");
			for (String value : values) {
				arguments += "<argument><name>" + value + "</name><direction>in</direction>"
						+ "<relatedStateVariable>A_ARG_TYPE_String</relatedStateVariable></argument>";
			}
		}
		return "<action><name>" + name + "</name><argumentList>" + arguments
				+ "</argumentList></action>";
	}

	private String soapResponse(String service, String action, String values) {
		return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
				+ "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
				+ " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
				+ "<u:" + action + "Response xmlns:u=\"urn:schemas-upnp-org:service:" + service + ":1\">"
				+ values + positionValues(action) + "</u:" + action + "Response></s:Body></s:Envelope>";
	}

	private String positionValues(String action) {
		if ("GetTransportInfo".equals(action)) {
			synchronized (stateLock) {
				return "<CurrentTransportState>" + transportState + "</CurrentTransportState>"
						+ "<CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>";
			}
		}
		if ("GetPositionInfo".equals(action)) {
			synchronized (stateLock) {
					return "<Track>1</Track><TrackDuration>" + formatTime(durationMs)
						+ "</TrackDuration><RelTime>" + formatTime(getPositionMsLocked())
						+ "</RelTime><AbsTime>" + formatTime(getPositionMsLocked())
						+ "</AbsTime><TrackURI>" + escapeXml(currentUri)
						+ "</TrackURI><TrackMetaData>" + escapeXml(currentUriMetaData)
						+ "</TrackMetaData>";
			}
		}
		if ("GetMediaInfo".equals(action)) {
			synchronized (stateLock) {
				return "<NrTracks>1</NrTracks><MediaDuration>" + formatTime(durationMs)
						+ "</MediaDuration><CurrentURI>" + escapeXml(currentUri)
						+ "</CurrentURI><CurrentURIMetaData>" + escapeXml(currentUriMetaData)
						+ "</CurrentURIMetaData>"
						+ "<NextURI>" + escapeXml(nextUri) + "</NextURI><NextURIMetaData>"
						+ escapeXml(nextUriMetaData) + "</NextURIMetaData>"
						+ "<PlayMedium>NETWORK</PlayMedium><RecordMedium>NOT_IMPLEMENTED</RecordMedium>"
						+ "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>";
			}
		}
		if ("GetDeviceCapabilities".equals(action)) {
			return "<PlayMedia>NETWORK</PlayMedia><RecMedia>NOT_IMPLEMENTED</RecMedia>"
					+ "<RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>";
		}
		if ("GetTransportSettings".equals(action)) {
			return "<PlayMode>NORMAL</PlayMode><RecQualityMode>NOT_IMPLEMENTED</RecQualityMode>";
		}
		if ("GetCurrentTransportActions".equals(action)) {
			return "<Actions>Play,Pause,Stop,Seek</Actions>";
		}
		return "";
	}

	/** Parsed media URL and HTTP headers carried by DLNA DIDL-Lite metadata. */
	private static final class DlnaMedia {
		private final String uri;
		private final HashMap<String, String> headers;

		private DlnaMedia(String uri, HashMap<String, String> headers) {
			this.uri = uri == null ? "" : uri;
			this.headers = headers == null ? new HashMap<String, String>() : headers;
		}
	}

	private static DlnaMedia parseDlnaMedia(String fallbackUri, String metadata) {
		String uri = fallbackUri == null ? "" : fallbackUri.trim();
		HashMap<String, String> headers = new HashMap<String, String>();
		if (metadata == null || metadata.length() == 0) {
			return new DlnaMedia(uri, headers);
		}
		String didl = unescape(metadata);
		Pattern resourcePattern = Pattern.compile(
				"<(?:[A-Za-z0-9_.-]+:)?res\\b([^>]*)>(.*?)</(?:[A-Za-z0-9_.-]+:)?res\\s*>",
				Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
		Matcher resourceMatcher = resourcePattern.matcher(didl);
		if (resourceMatcher.find()) {
			String candidate = unescape(resourceMatcher.group(2)).trim();
			if (candidate.length() > 0) {
				uri = candidate;
			}
			String attributes = resourceMatcher.group(1);
			addDlnaHeaderAttributes(attributes, headers);
			addProtocolInfoHeaders(attributeValue(attributes, "protocolInfo"), headers);
		}
		addDlnaHeaderTags(didl, headers);
		addDlnaHeaderBlocks(didl, headers);
		return new DlnaMedia(uri, headers);
	}

	private static void addDlnaHeaderAttributes(String attributes, HashMap<String, String> headers) {
		if (attributes == null || attributes.length() == 0) {
			return;
		}
		Matcher matcher = Pattern.compile(
				"([A-Za-z0-9_.:-]+)\\s*=\\s*(['\\\"])(.*?)\\2",
				Pattern.DOTALL).matcher(attributes);
		while (matcher.find()) {
			String name = canonicalDlnaHeaderName(matcher.group(1));
			if (name != null) {
				putDlnaHeader(headers, name, unescape(matcher.group(3)));
			}
		}
	}

	private static void addProtocolInfoHeaders(String protocolInfo, HashMap<String, String> headers) {
		if (protocolInfo == null || protocolInfo.length() == 0) {
			return;
		}
		String[] values = protocolInfo.split(";");
		for (String value : values) {
			int equals = value.indexOf('=');
			if (equals <= 0) {
				continue;
			}
			String name = canonicalDlnaHeaderName(value.substring(0, equals));
			if (name != null) {
				putDlnaHeader(headers, name, unescape(value.substring(equals + 1).trim()));
			}
		}
	}

	private static void addDlnaHeaderTags(String metadata, HashMap<String, String> headers) {
		Pattern pattern = Pattern.compile(
				"<(?:[A-Za-z0-9_.-]+:)?([A-Za-z0-9_.-]+)\\b[^>]*>(.*?)</(?:[A-Za-z0-9_.-]+:)?\\1\\s*>",
				Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
		Matcher matcher = pattern.matcher(metadata);
		while (matcher.find()) {
			String name = canonicalDlnaHeaderName(matcher.group(1));
			if (name != null) {
				putDlnaHeader(headers, name, unescape(matcher.group(2).trim()));
			}
		}
		Pattern namedHeader = Pattern.compile(
				"<(?:[A-Za-z0-9_.-]+:)?(?:header|httpHeader|requestHeader)\\b([^>]*)>(.*?)</(?:[A-Za-z0-9_.-]+:)?(?:header|httpHeader|requestHeader)\\s*>",
				Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
		matcher = namedHeader.matcher(metadata);
		while (matcher.find()) {
			String name = canonicalDlnaHeaderName(attributeValue(matcher.group(1), "name"));
			if (name != null) {
				putDlnaHeader(headers, name, unescape(matcher.group(2).trim()));
			}
		}
	}

	private static void addDlnaHeaderBlocks(String metadata, HashMap<String, String> headers) {
		Pattern pattern = Pattern.compile(
				"<(?:[A-Za-z0-9_.-]+:)?(?:headers|httpHeaders|requestHeaders|httpHeader)\\b[^>]*>(.*?)</(?:[A-Za-z0-9_.-]+:)?(?:headers|httpHeaders|requestHeaders|httpHeader)\\s*>",
				Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
		Matcher matcher = pattern.matcher(metadata);
		while (matcher.find()) {
			String block = unescape(matcher.group(1));
			String[] lines = block.split("[\\r\\n;]+");
			for (String line : lines) {
				int colon = line.indexOf(':');
				int equals = line.indexOf('=');
				int separator = colon > 0 ? colon : equals;
				if (separator <= 0) {
					continue;
				}
				String name = canonicalDlnaHeaderName(line.substring(0, separator));
				if (name != null) {
					putDlnaHeader(headers, name, line.substring(separator + 1).trim());
				}
			}
		}
	}

	private static String attributeValue(String attributes, String name) {
		if (attributes == null || name == null) {
			return "";
		}
		Matcher matcher = Pattern.compile(
				"(?:^|\\s)" + Pattern.quote(name) + "\\s*=\\s*(['\\\"])(.*?)\\1",
				Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(attributes);
		return matcher.find() ? unescape(matcher.group(2).trim()) : "";
	}

	private static String canonicalDlnaHeaderName(String name) {
		if (name == null) {
			return null;
		}
		String normalized = name.trim().toLowerCase(Locale.US).replace("_", "-");
		if ("user-agent".equals(normalized) || "useragent".equals(normalized)
				|| "ua".equals(normalized) || "http-user-agent".equals(normalized)) {
			return "User-Agent";
		}
		if ("referer".equals(normalized) || "referrer".equals(normalized)
				|| "http-referer".equals(normalized)) {
			return "Referer";
		}
		if ("cookie".equals(normalized) || "http-cookie".equals(normalized)) {
			return "Cookie";
		}
		if ("authorization".equals(normalized) || "http-authorization".equals(normalized)) {
			return "Authorization";
		}
		if ("accept".equals(normalized)) {
			return "Accept";
		}
		if ("accept-language".equals(normalized)) {
			return "Accept-Language";
		}
		if ("origin".equals(normalized)) {
			return "Origin";
		}
		if ("range".equals(normalized)) {
			return "Range";
		}
		return null;
	}

	private static void putDlnaHeader(HashMap<String, String> headers, String name, String value) {
		if (name != null && value != null && value.trim().length() > 0 && !headers.containsKey(name)) {
			headers.put(name, value.trim());
		}
	}

	private static String xmlAction(String body) {
		Matcher matcher = Pattern.compile("<[^:>]*:([^ >]+)|<([^ >]+)").matcher(body);
		while (matcher.find()) {
			String value = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
			if (!"Envelope".equals(value) && !"Body".equals(value)) {
				return value;
			}
		}
		return "Unknown";
	}

	private static String xmlTag(String body, String tag) {
		Pattern pattern = Pattern.compile("<(?:[A-Za-z0-9_]+:)?" + tag
				+ "(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_]+:)?" + tag + ">",
				Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
		Matcher matcher = pattern.matcher(body);
		return matcher.find() ? matcher.group(1).trim() : "";
	}

	private static String headerValue(String text, String name) {
		String[] lines = text.split("\\r?\\n");
		for (String line : lines) {
			int colon = line.indexOf(':');
			if (colon > 0 && name.equalsIgnoreCase(line.substring(0, colon).trim())) {
				return line.substring(colon + 1).trim();
			}
		}
		return "";
	}

	private static String unescape(String value) {
		return value.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
				.replace("&quot;", "\"").replace("&apos;", "'");
	}

	private static long parseTime(String value) {
		if (value == null) {
			return 0L;
		}
		try {
			String[] parts = value.trim().split(":");
			if (parts.length == 3) {
				double hours = Double.parseDouble(parts[0]);
				double minutes = Double.parseDouble(parts[1]);
				double seconds = Double.parseDouble(parts[2]);
				if (hours < 0.0 || minutes < 0.0 || seconds < 0.0
						|| minutes >= 60.0 || seconds >= 60.0) {
					return 0L;
				}
				double milliseconds = (hours * 3600.0 + minutes * 60.0 + seconds) * 1000.0;
				return milliseconds >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(0L, (long) milliseconds);
			}
		} catch (NumberFormatException ignored) {
			// Fall through to the zero position.
		}
		return 0L;
	}

	private static String formatTime(long milliseconds) {
		long seconds = Math.max(0, milliseconds / 1000);
		return String.format(Locale.US, "%02d:%02d:%02d", seconds / 3600,
				(seconds % 3600) / 60, seconds % 60);
	}

	private String localAddress() {
		return localAddressForCast(this);
	}

	static String localAddressForCast(Context context) {
		try {
			WifiManager manager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
			if (manager != null) {
				WifiInfo info = manager.getConnectionInfo();
				int address = info == null ? 0 : info.getIpAddress();
				if (address != 0) {
					return (address & 0xff) + "." + ((address >> 8) & 0xff) + "."
							+ ((address >> 16) & 0xff) + "." + ((address >> 24) & 0xff);
				}
			}
		} catch (RuntimeException ignored) {
			// Try the network interfaces below.
		}
		try {
			Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
			while (interfaces != null && interfaces.hasMoreElements()) {
				Enumeration<InetAddress> addresses = interfaces.nextElement().getInetAddresses();
				while (addresses.hasMoreElements()) {
					InetAddress address = addresses.nextElement();
					if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
						return address.getHostAddress();
					}
				}
			}
		} catch (Exception ignored) {
			// Use loopback when the network is not ready yet.
		}
		return "127.0.0.1";
	}

	private static void logError(String message, Exception exception) {
		android.util.Log.e("MTGA-Cast", message, exception);
	}

	private static final class EventSubscription {
		private final String sid;
		private final String service;
		private final String host;
		private final int port;
		private final String path;
		private long expiresAt;
		private int sequence;

		private EventSubscription(String sid, String service, String host, int port, String path,
				long expiresAt) {
			this.sid = sid;
			this.service = service;
			this.host = host;
			this.port = port;
			this.path = path;
			this.expiresAt = expiresAt;
		}

		private static EventSubscription create(String callback, long expiresAt, String service) {
			Matcher matcher = Pattern.compile("<(https?://[^>]+)>", Pattern.CASE_INSENSITIVE)
					.matcher(callback == null ? "" : callback);
			String value = matcher.find() ? matcher.group(1) : callback.trim();
			try {
				java.net.URL url = new java.net.URL(value);
				if (!"http".equalsIgnoreCase(url.getProtocol())) {
					throw new IllegalArgumentException("Unsupported GENA callback scheme");
				}
				int port = url.getPort() > 0 ? url.getPort() : 80;
				String path = url.getFile();
				if (path == null || path.length() == 0) {
					path = "/";
				}
				return new EventSubscription("uuid:" + UUID.randomUUID().toString(), service,
						url.getHost(), port, path, expiresAt);
			} catch (Exception exception) {
				throw new IllegalArgumentException("Invalid GENA callback", exception);
			}
		}
	}

	private static final class HttpResponse {
		private final int code;
		private final String reason;
		private final String body;
		private final String contentType;
		private final Map<String, String> headers = new HashMap<String, String>();

		private HttpResponse(int code, String reason, String body, String contentType) {
			this.code = code;
			this.reason = reason;
			this.body = body;
			this.contentType = contentType;
		}

		private static HttpResponse empty(int code, String reason) {
			return new HttpResponse(code, reason, "", "text/plain; charset=\"utf-8\"");
		}

		private static HttpResponse error(int code, String reason) {
			return empty(code, reason);
		}

		private static HttpResponse notFound() {
			return error(404, "Not Found");
		}

		private HttpResponse header(String name, String value) {
			headers.put(name, value);
			return this;
		}
	}

	private final class HttpRequest extends Thread {
		private final Socket socket;

		HttpRequest(Socket socket) {
			this.socket = socket;
		}

		@Override
		public void run() {
			try {
				BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
				String requestLine = readLine(input);
				if (requestLine.length() == 0) {
					return;
				}
				String[] requestParts = requestLine.split(" ");
				String method = requestParts.length > 0 ? requestParts[0] : "";
				String path = requestParts.length > 1 ? requestParts[1] : "/";
				int queryStart = path.indexOf('?');
				if (queryStart >= 0) {
					path = path.substring(0, queryStart);
				}
				while (path.length() > 1 && path.endsWith("/")) {
					path = path.substring(0, path.length() - 1);
				}
				String soapAction = "";
				int length = 0;
				Map<String, String> headers = new HashMap<String, String>();
				String header;
				while ((header = readLine(input)).length() > 0) {
					int colon = header.indexOf(':');
					if (colon > 0) {
						headers.put(header.substring(0, colon).trim().toLowerCase(Locale.US),
								header.substring(colon + 1).trim());
					}
					if (header.toLowerCase(Locale.US).startsWith("content-length:")) {
						try {
							length = Integer.parseInt(header.substring(header.indexOf(':') + 1).trim());
						} catch (NumberFormatException ignored) {
							length = 0;
						}
					}
					if (header.toLowerCase(Locale.US).startsWith("soapaction:")) {
						soapAction = header.substring(header.indexOf(':') + 1).trim();
					}
				}
				String body = length > 0 ? readBody(input, length) : "";
				HttpResponse response;
				if ("SUBSCRIBE".equalsIgnoreCase(method)) {
					try {
						response = handleSubscribe(path, headers);
					} catch (IllegalArgumentException exception) {
						response = HttpResponse.error(400, "Bad Request");
					}
				} else if ("UNSUBSCRIBE".equalsIgnoreCase(method)) {
					response = handleUnsubscribe(headers);
				} else if (("/apps/" + DIAL_APP_NAME).equals(path)) {
					boolean wasRunning = dialAppRunning;
					String dialBody = handleDial(method, path, body);
					boolean created = "POST".equalsIgnoreCase(method) && !wasRunning;
					response = dialBody == null ? HttpResponse.notFound()
							: new HttpResponse(created ? 201 : 200,
								created ? "Created" : "OK", dialBody,
								"application/xml; charset=\"utf-8\"");
					if (created) {
						response.header("Location", "http://" + localAddress() + ":" + httpPort
							+ "/apps/" + DIAL_APP_NAME);
					}
				} else if ("GET".equalsIgnoreCase(method)) {
					String result = handleGet(path);
					response = result == null ? HttpResponse.notFound()
							: new HttpResponse(200, "OK", result, "text/xml; charset=\"utf-8\"");
					if (result != null && "/dial/device.xml".equals(path)) {
						response.header("Application-URL", "http://" + localAddress() + ":"
								+ httpPort + "/apps/");
					}
				} else if ("POST".equalsIgnoreCase(method) || "SOAPAction".equalsIgnoreCase(method)) {
					response = new HttpResponse(200, "OK", handleSoap(path, soapAction, body),
							"text/xml; charset=\"utf-8\"");
				} else {
					response = HttpResponse.error(405, "Method Not Allowed");
				}
				writeResponse(response);
			} catch (Exception exception) {
				logError("HTTP request failed", exception);
			} finally {
				try {
					socket.close();
				} catch (IOException ignored) {
					// The client already closed the connection.
				}
			}
		}

		private void writeResponse(HttpResponse response) throws IOException {
			byte[] bytes = response.body.getBytes(UTF8);
			BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
			StringBuilder headers = new StringBuilder("HTTP/1.1 ")
					.append(response.code).append(' ').append(response.reason).append("\r\n")
					.append("Content-Type: ").append(response.contentType).append("\r\n")
					.append("Content-Length: ").append(bytes.length).append("\r\n");
			for (Map.Entry<String, String> entry : response.headers.entrySet()) {
				headers.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
			}
			headers.append("Connection: close\r\n\r\n");
			output.write(headers.toString().getBytes(Charset.forName("US-ASCII")));
			output.write(bytes);
			output.flush();
		}
	}

	private static String readLine(InputStream input) throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		int value;
		while ((value = input.read()) >= 0) {
			if (value == '\n') {
				break;
			}
			if (value != '\r') {
				output.write(value);
			}
		}
		return output.toString("US-ASCII");
	}

	private static String readBody(InputStream input, int length) throws IOException {
		byte[] buffer = new byte[length];
		int offset = 0;
		while (offset < length) {
			int count = input.read(buffer, offset, length - offset);
			if (count < 0) {
				break;
			}
			offset += count;
		}
		return new String(buffer, 0, offset, UTF8);
	}
}
