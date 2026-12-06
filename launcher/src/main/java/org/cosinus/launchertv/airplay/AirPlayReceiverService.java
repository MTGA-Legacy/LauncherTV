package org.cosinus.launchertv.airplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Point;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.WindowManager;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

import org.cosinus.launchertv.airplay.protocol.AirPlayServer;
import org.cosinus.launchertv.airplay.protocol.MulticastDnsResponder;
import org.cosinus.launchertv.airplay.protocol.ReceiverConfiguration;
import org.cosinus.launchertv.airplay.protocol.ReceiverListener;
import org.cosinus.launchertv.airplay.protocol.ReceiverLog;
import org.cosinus.launchertv.CastReceiverService;
import org.cosinus.launchertv.airplay.protocol.NowPlayingInfo;

/**
 * Foreground service that keeps the receiver discoverable, owns the network servers, and routes
 * media to the renderers and the full screen display.
 */
public final class AirPlayReceiverService extends Service implements ReceiverListener {
	public static final String ACTION_PLAYER_STATE =
			"org.cosinus.launchertv.airplay.PLAYER_STATE";
	public static final String EXTRA_STATE = "state";
	public static final String EXTRA_AIRPLAY_MODE = "airplay_mode";
	public static final String EXTRA_START_POSITION = "start_position";
	public static final String EXTRA_START_POSITION_RELATIVE = "start_position_relative";

    private static final String TAG = "AirPlayReceiverService";
    private static final int NOTIFICATION_IDENTIFIER = 1;
    private static final String CHANNEL_IDENTIFIER = "receiver";
    private static final int CONTROL_PORT = 7000;
    private static final int MAXIMUM_FRAMES_PER_SECOND = 30;
    private static final String ACTION_RESTART = "org.cosinus.launchertv.airplay.RESTART";

    /** What the status screen shows. */
    static final class Status {
        final boolean advertising;
        final String name;
        final String address;
        final String activity;

        Status(boolean advertising, String name, String address, String activity) {
            this.advertising = advertising;
            this.name = name;
            this.address = address;
            this.activity = activity;
        }
    }

    interface StatusObserver {
        void onStatusChanged(Status status);
    }

    private static volatile AirPlayReceiverService instance;
    private static volatile StatusObserver statusObserver;
    private static volatile Status status = new Status(false, "", "", "Starting");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private HandlerThread workerThread;
    private Handler worker;

    private final VideoRenderer videoRenderer = new VideoRenderer();
    private final AudioRenderer audioRenderer = new AudioRenderer();

    private AirPlayServer server;
    private MulticastDnsResponder responder;
    private InetAddress advertisedAddress;

    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;

    private volatile boolean mirroring;
    private volatile boolean audioPlaying;
    private volatile boolean photoShowing;
    private volatile boolean videoUrlPlaying;
    private volatile String pairingPin;
    private volatile String clientName;
    private volatile Bitmap photo;
    private volatile NowPlayingInfo nowPlayingInfo;

    static void start(Context context) {
        startWithIntent(context, new Intent(context, AirPlayReceiverService.class));
    }

    static void restart(Context context) {
        startWithIntent(context, new Intent(context, AirPlayReceiverService.class).setAction(ACTION_RESTART));
    }

    private static void startWithIntent(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static AirPlayReceiverService instance() {
        return instance;
    }

    static void setStatusObserver(StatusObserver observer) {
        statusObserver = observer;
        if (observer != null) {
            observer.onStatusChanged(status);
        }
    }

    VideoRenderer videoRenderer() {
        return videoRenderer;
    }

    Bitmap currentPhoto() {
        return photo;
    }

    String currentPairingPin() {
        return pairingPin;
    }

    boolean isMirroring() {
        return mirroring;
    }

    /** Requests a new IDR frame when the display surface has just been recreated. */
    void requestKeyFrame() {
        if (!mirroring) {
            return;
        }
        final AirPlayServer current = server;
        if (current != null) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    current.requestKeyFrame();
                }
            });
        }
    }

    /** Accepts the H.264 video portion of a Lelink v1 mirror session. */
    public void acceptLelinkMirrorConfig(byte[] sps, byte[] pps, int width, int height) {
        if (sps == null || pps == null || sps.length == 0 || pps.length == 0) {
            return;
        }
        mirroring = true;
        clientName = "Lelink device";
        videoRenderer.onParameters(sps, pps, width, height);
        updateActivityStatus();
        showDisplay();
    }

    /** Accepts one H.264 access unit from a Lelink v1 mirror session. */
    public void acceptLelinkMirrorFrame(byte[] frame, boolean keyFrame, int width, int height) {
        if (!mirroring || frame == null || frame.length == 0) {
            return;
        }
        videoRenderer.onFrame(frame, System.nanoTime(), keyFrame);
    }

    /** Starts the shared AAC-ELD output for a Lelink v1 mirror audio track. */
    public void acceptLelinkMirrorAudioStarted(int sampleRate, int samplesPerFrame) {
        onAudioStarted(8, samplesPerFrame, sampleRate, true);
    }

    /** Queues one raw AAC-ELD access unit received from a Lelink RTP packet. */
    public void acceptLelinkMirrorAudioFrame(byte[] frame) {
        if (audioPlaying && frame != null && frame.length > 0) {
            onAudioFrame(frame, 0);
        }
    }

    /** Stops audio output when the Lelink mirror audio track closes. */
    public void acceptLelinkMirrorAudioStopped() {
        if (audioPlaying) {
            onAudioStopped();
        }
    }

    /** Ends the display state for a Lelink v1 mirror session. */
    public void acceptLelinkMirrorStopped() {
        if (!mirroring) {
            return;
        }
        mirroring = false;
        videoRenderer.reset();
        updateActivityStatus();
        closeDisplayIfIdle();
    }

    /** Ends the current AirPlay session, as when the user presses Back on the display. */
    void disconnectClient() {
        final AirPlayServer current = server;
        if (current != null) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    current.disconnectStreamingClient();
                }
            });
        }
        photoShowing = false;
        photo = null;
        nowPlayingInfo = null;
    }

    /** Sends a TV remote media command back to the active AirPlay sender. */
    void sendMediaRemoteCommand(final int commandNumber) {
        final AirPlayServer current = server;
        if (current != null && worker != null) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    current.sendMediaRemoteCommand(commandNumber);
                }
            });
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        ReceiverLog.setSink(new ReceiverLog.Sink() {
            @Override
            public void write(int level, String tag, String message, Throwable error) {
                String fullTag = "AirPlay." + tag;
                if (error != null) {
                    Log.println(level, fullTag, message + "\n" + Log.getStackTraceString(error));
                } else {
                    Log.println(level, fullTag, message);
                }
            }
        });

        startForeground(NOTIFICATION_IDENTIFIER, buildNotification("Starting"));

        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        multicastLock = wifi.createMulticastLock("AirPlayReceiver");
        multicastLock.setReferenceCounted(false);
        multicastLock.acquire();
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AirPlayReceiver");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirPlayReceiver:streaming");
        wakeLock.setReferenceCounted(false);

        workerThread = new HandlerThread("ReceiverWorker");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());

        registerReceiver(connectivityReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        videoRenderer.start();
        worker.post(startReceiver);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_PLAYER_STATE.equals(intent.getAction())) {
            String state = intent.getStringExtra(EXTRA_STATE);
            videoUrlPlaying = "PLAYING".equals(state);
            if ("STOPPED".equals(state)) {
                videoUrlPlaying = false;
            }
            updateActivityStatus();
        }
        if (intent != null && ACTION_RESTART.equals(intent.getAction())) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    stopReceiver();
                    startReceiver.run();
                }
            });
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        unregisterReceiver(connectivityReceiver);
        worker.removeCallbacksAndMessages(null);
        worker.post(new Runnable() {
            @Override
            public void run() {
                stopReceiver();
            }
        });
        workerThread.quitSafely();
        videoRenderer.stop();
        audioRenderer.stop();
        if (multicastLock.isHeld()) multicastLock.release();
        if (wifiLock.isHeld()) wifiLock.release();
        if (wakeLock.isHeld()) wakeLock.release();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private final Runnable startReceiver = new Runnable() {
        @Override
        public void run() {
            if (server != null) {
                return;
            }
            ReceiverSettings settings = new ReceiverSettings(AirPlayReceiverService.this);
            NetworkAddresses network = NetworkAddresses.find();
            if (network == null) {
                publishStatus(false, settings.name(), "", "Waiting for a network connection");
                worker.postDelayed(this, 5000);
                return;
            }
            Point size = videoSize(settings.videoHeight());
            ReceiverConfiguration configuration = new ReceiverConfiguration(settings.name(),
                    settings.deviceIdentifier(), settings.identitySeed(), size.x, size.y,
                    MAXIMUM_FRAMES_PER_SECOND, CONTROL_PORT);
            try {
                server = new AirPlayServer(configuration, AirPlayReceiverService.this,
                        new AirPlayServer.PairingStore() {
                            @Override
                            public byte[] find(byte[] identifier) {
                                return settings.hapControllerPublicKey(identifier);
                            }

                            @Override
                            public void save(byte[] identifier, byte[] publicKey) {
                                settings.saveHapController(identifier, publicKey);
                            }
                        });
                server.start();
                List<MulticastDnsResponder.Service> services = new ArrayList<>();
                services.add(new MulticastDnsResponder.Service(configuration.name, "_airplay._tcp.local",
                        CONTROL_PORT, server.airPlayTxtRecord()));
                services.add(new MulticastDnsResponder.Service(configuration.raopInstanceName(), "_raop._tcp.local",
                        CONTROL_PORT, server.raopTxtRecord()));
                responder = new MulticastDnsResponder(network.address, network.networkInterface,
                        configuration.hostName(), services);
                responder.start();
                advertisedAddress = network.address;
                ReceiverLog.i(TAG, "Advertising \"" + configuration.name + "\" at " + network.address.getHostAddress()
                        + " on " + network.networkInterface.getName() + ", display " + size.x + "x" + size.y);
                publishStatus(true, configuration.name, network.address.getHostAddress(), "Ready");
            } catch (Exception error) {
                ReceiverLog.e(TAG, "Could not start the receiver", error);
                stopReceiver();
                publishStatus(false, settings.name(), network.address.getHostAddress(),
                        "Could not start: " + error.getMessage() + ". Retrying.");
                worker.postDelayed(this, 5000);
            }
        }
    };

    private void stopReceiver() {
        if (responder != null) {
            responder.stop();
            responder = null;
        }
        if (server != null) {
            server.stop();
            server = null;
        }
        advertisedAddress = null;
    }

    private final BroadcastReceiver connectivityReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            worker.postDelayed(new Runnable() {
                @Override
                public void run() {
                    NetworkAddresses network = NetworkAddresses.find();
                    InetAddress current = network == null ? null : network.address;
                    boolean changed = current == null ? advertisedAddress != null : !current.equals(advertisedAddress);
                    if (changed) {
                        ReceiverLog.i(TAG, "Network changed to " + current + ", restarting receiver");
                        stopReceiver();
                        worker.removeCallbacks(startReceiver);
                        startReceiver.run();
                    }
                }
            }, 1500);
        }
    };

    private Point videoSize(int height) {
        if (height <= 720) {
            return new Point(1280, 720);
        }
        return new Point(1920, 1080);
    }

    /** API19 devices use the stable 720p/1080p AirPlay profile. */
    static boolean supportsUltraHighDefinition(Context context) {
        return false;
    }

    // ------------------------------------------------------------------ status

    private void publishStatus(boolean advertising, String name, String address, String activity) {
        final Status next = new Status(advertising, name, address, activity);
        status = next;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                StatusObserver observer = statusObserver;
                if (observer != null) {
                    observer.onStatusChanged(next);
                }
                NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                manager.notify(NOTIFICATION_IDENTIFIER, buildNotification(next.activity));
            }
        });
    }

    private synchronized void updateActivityStatus() {
        String activity;
        String client = clientName != null ? clientName : "a device";
        if (mirroring && audioPlaying) {
            activity = "Mirroring " + client + " with sound";
        } else if (mirroring) {
            activity = "Mirroring " + client;
        } else if (audioPlaying) {
            NowPlayingInfo track = nowPlayingInfo;
            activity = "Playing " + (track == null ? "audio" : track.displayTitle()) + " from " + client;
        } else if (photoShowing) {
            activity = "Showing a photo";
        } else if (videoUrlPlaying) {
            activity = "Playing AirPlay video";
        } else if (clientName != null) {
            activity = "Connected to " + client;
        } else {
            activity = "Ready";
        }
        Status current = status;
        publishStatus(current.advertising, current.name, current.address, activity);

        boolean streaming = mirroring || audioPlaying;
        if (streaming && !wakeLock.isHeld()) {
            wakeLock.acquire();
        } else if (!streaming && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, org.cosinus.launchertv.Launcher.class),
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            manager.createNotificationChannel(new NotificationChannel(CHANNEL_IDENTIFIER,
                    "AirPlay", NotificationManager.IMPORTANCE_LOW));
            builder = new Notification.Builder(this, CHANNEL_IDENTIFIER);
        } else {
            builder = new Notification.Builder(this).setPriority(Notification.PRIORITY_LOW);
        }
        return builder.setContentTitle("MTGA LauncherTV AirPlay")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }

    // ------------------------------------------------------------------ display

    private void showDisplay() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                Intent intent = new Intent(AirPlayReceiverService.this, AirPlayDisplayActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
                startActivity(intent);
                AirPlayDisplayActivity.refreshPhoto();
            }
        });
    }

    private void closeDisplayIfIdle() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!mirroring && !photoShowing) {
                    AirPlayDisplayActivity.closeIfOpen();
                } else {
                    AirPlayDisplayActivity.refreshPhoto();
                }
            }
        });
    }

    // ------------------------------------------------------------------ ReceiverListener

    @Override
    public void onPairingPin(String pin) {
        pairingPin = pin;
        updateActivityStatus();
        if (pin == null) {
            closeDisplayIfIdle();
        } else {
            showDisplay();
        }
    }

    @Override
    public void onClientConnected(String name, String model) {
        clientName = name;
        updateActivityStatus();
    }

    @Override
    public void onClientDisconnected() {
        clientName = null;
        mirroring = false;
        audioPlaying = false;
        videoUrlPlaying = false;
        photoShowing = false;
        photo = null;
        nowPlayingInfo = null;
        videoRenderer.reset();
        audioRenderer.stop();
        broadcastVideoCommand(CastReceiverService.COMMAND_STOP, 0);
        updateActivityStatus();
        closeDisplayIfIdle();
    }

    @Override
    public void onMirroringStarted() {
        mirroring = true;
        photoShowing = false;
        photo = null;
        videoRenderer.reset();
        updateActivityStatus();
        showDisplay();
    }

    @Override
    public void onMirroringStopped() {
        mirroring = false;
        videoRenderer.reset();
        updateActivityStatus();
        closeDisplayIfIdle();
    }

    @Override
    public void onVideoParameters(byte[] sequenceParameterSet, byte[] pictureParameterSet, int width, int height) {
        videoRenderer.onParameters(sequenceParameterSet, pictureParameterSet, width, height);
    }

    @Override
    public void onVideoFrame(byte[] accessUnit, long timestampNanoseconds, boolean keyFrame) {
        videoRenderer.onFrame(accessUnit, timestampNanoseconds, keyFrame);
    }

    @Override
    public void onAudioStarted(int compressionType, int samplesPerFrame, int sampleRate, boolean screenAudio) {
        audioPlaying = true;
        audioRenderer.start(compressionType, samplesPerFrame, sampleRate, screenAudio);
        updateActivityStatus();
    }

    @Override
    public void onAudioFrame(byte[] frame, long rtpTimestamp) {
        audioRenderer.onFrame(frame, rtpTimestamp);
    }

    @Override
    public void onAudioFlush() {
        audioRenderer.flush();
    }

    @Override
    public void onAudioStopped() {
        audioPlaying = false;
        audioRenderer.stop();
        updateActivityStatus();
    }

    @Override
    public void onAudioRate(float rate) {
        audioRenderer.setPlaying(rate != 0.0f);
    }

    @Override
    public void onAudioRateAnchor(float rate, long rtpTimestamp, long localMonotonicNanos) {
        audioRenderer.setRateAnchor(rate, rtpTimestamp, localMonotonicNanos);
    }

    @Override
    public void onAudioSyncAnchor(long rtpTimestamp, long localMonotonicNanos) {
        audioRenderer.updateRateAnchor(rtpTimestamp, localMonotonicNanos);
    }

    @Override
    public void onAudioSeek(double positionSeconds) {
        audioRenderer.seek(Math.max(0.0, positionSeconds));
    }

    @Override
    public void onVolume(float decibels) {
        ReceiverLog.i(TAG, "Volume " + decibels + " dB");
        audioRenderer.setVolume(decibels);
    }

    @Override
    public void onNowPlaying(NowPlayingInfo info) {
        nowPlayingInfo = info;
        updateActivityStatus();
    }

    @Override
    public void onPhoto(byte[] image) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, bounds);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (bounds.outWidth / (options.inSampleSize * 2) >= 1920 || bounds.outHeight / (options.inSampleSize * 2) >= 1080) {
            options.inSampleSize *= 2;
        }
        Bitmap decoded = BitmapFactory.decodeByteArray(image, 0, image.length, options);
        if (decoded == null) {
            ReceiverLog.w(TAG, "Could not decode a photo of " + image.length + " bytes");
            return;
        }
        ReceiverLog.i(TAG, "Photo " + decoded.getWidth() + "x" + decoded.getHeight());
        photo = decoded;
        photoShowing = true;
        updateActivityStatus();
        showDisplay();
    }

    @Override
    public void onPhotoStopped() {
        photoShowing = false;
        photo = null;
        updateActivityStatus();
        closeDisplayIfIdle();
    }

    @Override
    public void onVideoUrl(String url, double startPosition, boolean relativePosition,
            Map<String, String> headers) {
        videoUrlPlaying = true;
        updateActivityStatus();
        HashMap<String, String> requestedHeaders = new HashMap<String, String>();
        if (headers != null) {
            requestedHeaders.putAll(headers);
        }
        Intent intent = new Intent(this, org.cosinus.launchertv.CastPlaybackActivity.class)
                .putExtra(CastReceiverService.EXTRA_URL, url)
                .putExtra(CastReceiverService.EXTRA_HEADERS, requestedHeaders)
                .putExtra(EXTRA_AIRPLAY_MODE, true)
                .putExtra(EXTRA_START_POSITION, startPosition)
                .putExtra(EXTRA_START_POSITION_RELATIVE, relativePosition)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(intent);
        } catch (RuntimeException error) {
            videoUrlPlaying = false;
            updateActivityStatus();
            ReceiverLog.e("AirPlayReceiverService", "Unable to open AirPlay URL player", error);
        }
    }

    @Override
    public void onVideoUrlStopped() {
        videoUrlPlaying = false;
        broadcastVideoCommand(CastReceiverService.COMMAND_STOP, 0);
        updateActivityStatus();
    }

    @Override
    public void onVideoUrlRate(float rate) {
        if (rate == 0.0f) {
            broadcastVideoCommand(CastReceiverService.COMMAND_PAUSE, 0);
        } else {
            broadcastVideoCommand(CastReceiverService.COMMAND_PLAY, 0);
        }
    }

    @Override
    public void onVideoUrlScrub(double positionSeconds) {
        broadcastVideoCommand(CastReceiverService.COMMAND_SEEK,
                Math.max(0, (long) positionSeconds));
    }

    private void broadcastVideoCommand(String command, long seekSeconds) {
        Intent intent = new Intent(CastReceiverService.ACTION_CAST_COMMAND)
                .setPackage(getPackageName())
                .putExtra(CastReceiverService.EXTRA_COMMAND, command)
                .putExtra(CastReceiverService.EXTRA_SEEK_SECONDS, seekSeconds);
        sendBroadcast(intent);
    }
}
