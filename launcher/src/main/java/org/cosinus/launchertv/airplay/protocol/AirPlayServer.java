package org.cosinus.launchertv.airplay.protocol;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * The AirPlay control server. One TCP port serves both RTSP (pairing, FairPlay, stream SETUP) and
 * HTTP (photos). Only one client streams at a time; a new client takes over from the previous one.
 */
public final class AirPlayServer {

    public interface PairingStore {
        byte[] find(byte[] identifier);

        void save(byte[] identifier, byte[] publicKey);
    }

    private static final String TAG = "AirPlayServer";
    private static final Charset ASCII = Charset.forName("US-ASCII");
    private static final int MAXIMUM_CONNECTIONS = 16;
    /** AirPlay photo preloading is session scoped; keep a small LRU in memory. */
    private static final int MAXIMUM_CACHED_PHOTOS = 8;
    private static final long MAXIMUM_CACHED_PHOTO_BYTES = 24L * 1024L * 1024L;

    private final ReceiverConfiguration configuration;
    private final ReceiverListener listener;
    private final byte[] airPlayTxtRecord;
    private final byte[] raopTxtRecord;
    private final PairingStore pairingStore;
    /**
     * HAP pairing state is keyed by sender address instead of a single TCP
     * connection.  Apple clients normally reuse one connection, but a
     * reconnect between SRP M1/M3/M5 is valid during Wi-Fi handover.
     */
    private final Map<String, HapPairing> hapPairings = new LinkedHashMap<>();

    private ServerSocket serverSocket;
    /** Separate TCP endpoint used by native AirPlay 2 event messages. */
    private ServerSocket eventServerSocket;
    private Thread acceptThread;
    private Thread eventAcceptThread;
    private volatile boolean running;
    private final List<Connection> connections = new ArrayList<>();
    private Connection streamingConnection;
    /** Legacy PIN pairing deliberately survives the short /pair-pin-start connection. */
    private final Object legacyPinLock = new Object();
    private LegacyPinPairing legacyPinPairing;
    /** Shared PIN shown on the receiver while either HAP or legacy pairing is active. */
    private String pairingPin;
    /** At most one audio stream may feed the speaker, whichever connection set it up. */
    private AudioStreamReceiver activeAudioReceiver;
    private final Map<String, byte[]> cachedPhotos = new LinkedHashMap<String, byte[]>(
            16, 0.75f, true);
    private long cachedPhotoBytes;
    /** Separate from the server lock, which is taken before connection locks; this one is taken after. */
    private final Object audioLock = new Object();

    private void beginLegacyPinPairing() {
        synchronized (legacyPinLock) {
            String pin = LegacyPinPairing.randomPin();
            pairingPin = pin;
            legacyPinPairing = new LegacyPinPairing(pin,
                    LegacyPairing.publicKeyForSeed(configuration.identitySeed));
            listener.onPairingPin(pin);
        }
    }

    /** Creates a visible PIN for clients that start HAP Pair-Setup directly. */
    private String ensurePairingPin() {
        synchronized (legacyPinLock) {
            if (pairingPin == null) {
                pairingPin = LegacyPinPairing.randomPin();
                listener.onPairingPin(pairingPin);
            }
            return pairingPin;
        }
    }

    private void clearPairingPin() {
        synchronized (legacyPinLock) {
            pairingPin = null;
            legacyPinPairing = null;
            listener.onPairingPin(null);
        }
    }

    private LegacyPinPairing.Result handleLegacyPinPairing(Map<String, Object> plist) {
        synchronized (legacyPinLock) {
            if (legacyPinPairing == null) {
                // Some managed clients skip /pair-pin-start and send the first
                // SRP plist directly; prime a session for that dialect too.
                String pin = LegacyPinPairing.randomPin();
                pairingPin = pin;
                legacyPinPairing = new LegacyPinPairing(pin,
                        LegacyPairing.publicKeyForSeed(configuration.identitySeed));
                listener.onPairingPin(pin);
            }
            LegacyPinPairing.Result result = legacyPinPairing.handle(plist);
            if (result.failed) {
                legacyPinPairing = null;
                pairingPin = null;
                listener.onPairingPin(null);
            } else if (result.complete) {
                // The public identity is already stable in ReceiverSettings;
                // keep the completed marker only as an audit state and discard
                // the SRP material so a later pairing starts fresh.
                legacyPinPairing = null;
                pairingPin = null;
                listener.onPairingPin(null);
            }
            return result;
        }
    }

    public AirPlayServer(ReceiverConfiguration configuration, ReceiverListener listener) {
        this(configuration, listener, null);
    }

    public AirPlayServer(ReceiverConfiguration configuration, ReceiverListener listener,
            PairingStore pairingStore) {
        this.configuration = configuration;
        this.listener = listener;
        this.pairingStore = pairingStore;
        airPlayTxtRecord = MulticastDnsResponder.encodeTxtRecord(configuration.airPlayTxt());
        raopTxtRecord = MulticastDnsResponder.encodeTxtRecord(configuration.raopTxt());
    }

    private synchronized HapPairing hapPairingFor(InetAddress peer) {
        String key = peer == null ? "unknown" : peer.getHostAddress();
        HapPairing pairing = hapPairings.get(key);
        if (pairing == null) {
            pairing = new HapPairing(configuration.identitySeed,
                    configuration.pairingIdentifier(), pairingStore == null ? null : new HapPairing.Store() {
                        @Override
                        public byte[] find(byte[] identifier) {
                            return pairingStore.find(identifier);
                        }

                        @Override
                        public void save(byte[] identifier, byte[] publicKey) {
                            pairingStore.save(identifier, publicKey);
                        }
                    });
            hapPairings.put(key, pairing);
        }
        return pairing;
    }

    public byte[] airPlayTxtRecord() {
        return airPlayTxtRecord;
    }

    public byte[] raopTxtRecord() {
        return raopTxtRecord;
    }

    public synchronized void start() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(configuration.controlPort));
        eventServerSocket = new ServerSocket(0);
        eventServerSocket.setReuseAddress(true);
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "AirPlayAccept");
        acceptThread.start();
        eventAcceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                eventLoop();
            }
        }, "AirPlayEvents");
        eventAcceptThread.start();
        ReceiverLog.i(TAG, "Listening on port " + configuration.controlPort);
        ReceiverLog.i(TAG, "AirPlay 2 event port " + eventServerSocket.getLocalPort());
    }

    public void stop() {
        List<Connection> open;
        synchronized (this) {
            running = false;
            hapPairings.clear();
            try {
                if (serverSocket != null) serverSocket.close();
            } catch (IOException ignored) {
            }
            try {
                if (eventServerSocket != null) eventServerSocket.close();
            } catch (IOException ignored) {
            }
            open = new ArrayList<>(connections);
        }
        for (Connection connection : open) {
            connection.close();
        }
    }

    private void eventLoop() {
        while (running) {
            Socket socket = null;
            try {
                socket = eventServerSocket.accept();
                socket.setTcpNoDelay(true);
                socket.setKeepAlive(true);
                final Connection owner;
                boolean acceptedForOwner = false;
                synchronized (this) {
                    owner = streamingConnection;
                    if (owner != null && !owner.closed && owner.acceptsPeer(socket.getInetAddress())) {
                        owner.replaceEventSocket(socket);
                        acceptedForOwner = true;
                    }
                }
                if (!acceptedForOwner) {
                    ReceiverLog.w(TAG, "Refusing an AirPlay event channel without a matching RTSP session or peer");
                    continue;
                }
                final Socket acceptedSocket = socket;
                Thread eventThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        serveEventSocket(acceptedSocket, owner);
                    }
                }, "AirPlayEventConnection");
                eventThread.start();
                socket = null;
            } catch (IOException error) {
                if (running) {
                    ReceiverLog.w(TAG, "AirPlay event channel failed", error);
                }
            } finally {
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private void serveEventSocket(Socket socket, Connection owner) {
        try {
            InputStream rawIn = new BufferedInputStream(socket.getInputStream());
            OutputStream rawOut = new BufferedOutputStream(socket.getOutputStream());
            byte[][] keys = owner.hapPairing.eventSessionKeys();
            InputStream in = keys == null ? rawIn : new HapFrameInputStream(rawIn, keys[1]);
            OutputStream out = keys == null ? rawOut : new HapFrameOutputStream(rawOut, keys[0]);
            owner.setEventOutput(socket, out);
            owner.sendEventInfoIfRecorded();
            while (running && owner.ownsEventSocket(socket)) {
                ControlMessage request = ControlMessage.read(in);
                if (request == null) {
                    break;
                }
                // The peer's reply to our unsolicited updateInfo request is a
                // response line, not another event command.
                if (request.method.startsWith("RTSP/") || request.method.startsWith("HTTP/")) {
                    continue;
                }
                ReceiverLog.i(TAG, "AirPlay event " + request.method + " " + request.path);
                owner.handleEvent(request);
                ControlMessage.Response response = new ControlMessage.Response();
                response.header("Server", "AirTunes/" + ReceiverConfiguration.SOURCE_VERSION);
                // AirPlay controllers use this acknowledgement as the event-channel
                // keepalive. Returning a zero latency avoids making the remote
                // control path look like a media stream.
                response.header("Audio-Latency", "0");
                String cseq = request.header("CSeq");
                if (cseq != null) {
                    response.header("CSeq", cseq);
                }
                synchronized (owner) {
                    response.write(out, request.protocol);
                }
            }
        } catch (IOException | RuntimeException error) {
            if (running) {
                ReceiverLog.i(TAG, "AirPlay event connection ended: " + error);
            }
        } finally {
            owner.clearEventSocket(socket);
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void sendEventInfo(OutputStream out, Connection owner) throws IOException {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("type", "updateInfo");
        command.put("value", owner.receiverInfo(true));
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("CSeq", "0");
        headers.put("Content-Type", "application/x-apple-binary-plist");
        ControlMessage.writeRequest(out, "POST", "/command", "RTSP/1.0", headers,
                BinaryPropertyList.write(command));
    }

    private synchronized int eventPort() {
        return eventServerSocket == null ? 0 : eventServerSocket.getLocalPort();
    }

    /** Ends the current client's streams, for example when the user presses Back on the remote. */
    public void disconnectStreamingClient() {
        Connection current;
        synchronized (this) {
            current = streamingConnection;
        }
        if (current != null) {
            current.close();
        }
    }

    /** Asks the active sender to refresh the picture after a surface reset. */
    public void requestKeyFrame() {
        Connection current;
        synchronized (this) {
            current = streamingConnection;
        }
        if (current != null) {
            current.sendEventCommand("forceKeyFrame");
        }
    }

    /** Sends a MediaRemote command back to the AirPlay sender from a TV control. */
    public void sendMediaRemoteCommand(int commandNumber) {
        Connection current;
        synchronized (this) {
            current = streamingConnection;
        }
        if (current != null) {
            current.sendMediaRemoteCommand(commandNumber);
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                socket.setTcpNoDelay(true);
                final Connection connection = new Connection(socket);
                synchronized (this) {
                    if (connections.size() >= MAXIMUM_CONNECTIONS) {
                        ReceiverLog.w(TAG, "Refusing connection from " + connection.remoteAddress + ": too many open");
                        socket.close();
                        continue;
                    }
                    connections.add(connection);
                }
                Thread thread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        connection.run();
                    }
                }, "AirPlayConnection-" + socket.getInetAddress().getHostAddress());
                thread.start();
            } catch (IOException error) {
                if (running) {
                    ReceiverLog.w(TAG, "Accept failed", error);
                }
            }
        }
    }

    private synchronized void claimStreaming(Connection connection) {
        Connection previous = streamingConnection;
        if (previous != null && previous != connection) {
            ReceiverLog.i(TAG, "New client takes over from " + previous.remoteAddress);
            // Close the old control connection as well as its media sockets. This prevents
            // a stale sender from issuing /stop, /rate or /scrub after takeover.
            previous.close();
            clearCachedPhotos();
        }
        streamingConnection = connection;
    }

    /** Stores one JPEG asset for AirPlay's cacheOnly/displayCached photo flow. */
    private synchronized void cachePhoto(String assetKey, byte[] image) {
        if (assetKey == null || assetKey.length() == 0 || image == null || image.length == 0
                || image.length > MAXIMUM_CACHED_PHOTO_BYTES) {
            return;
        }
        byte[] previous = cachedPhotos.remove(assetKey);
        if (previous != null) {
            cachedPhotoBytes -= previous.length;
        }
        cachedPhotos.put(assetKey, image.clone());
        cachedPhotoBytes += image.length;
        while (cachedPhotos.size() > MAXIMUM_CACHED_PHOTOS
                || cachedPhotoBytes > MAXIMUM_CACHED_PHOTO_BYTES) {
            java.util.Iterator<Map.Entry<String, byte[]>> iterator = cachedPhotos.entrySet().iterator();
            if (!iterator.hasNext()) {
                break;
            }
            Map.Entry<String, byte[]> eldest = iterator.next();
            cachedPhotoBytes -= eldest.getValue().length;
            iterator.remove();
        }
    }

    /** Returns a copy so the protocol layer never exposes its mutable cache entry. */
    private synchronized byte[] cachedPhoto(String assetKey) {
        byte[] image = assetKey == null ? null : cachedPhotos.get(assetKey);
        return image == null ? null : image.clone();
    }

    private synchronized void clearCachedPhotos() {
        cachedPhotos.clear();
        cachedPhotoBytes = 0;
    }

    private void activateAudioReceiver(AudioStreamReceiver receiver) {
        synchronized (audioLock) {
            if (activeAudioReceiver != null && activeAudioReceiver != receiver && activeAudioReceiver.isRunning()) {
                ReceiverLog.w(TAG, "Stopping a second audio stream that was still running");
                activeAudioReceiver.stop();
            }
            activeAudioReceiver = receiver;
        }
    }

    private synchronized boolean releaseStreaming(Connection connection) {
        connections.remove(connection);
        if (streamingConnection == connection) {
            streamingConnection = null;
            return true;
        }
        return false;
    }

    // --------------------------------------------------------------------- connection

    private final class Connection {
        final Socket socket;
        final InetAddress peerAddress;
        final String remoteAddress;
        /** Stable RTSP media-session token for this control connection. */
        final String sessionIdentifier = UUID.randomUUID().toString().replace("-", "");
        final LegacyPairing pairing;
        private Socket eventSocket;
        private OutputStream eventOutput;
        private int eventSequence;
        private boolean eventInfoSent;
        final org.cosinus.launchertv.airplay.protocol.fairplay.FairPlay fairPlay =
                new org.cosinus.launchertv.airplay.protocol.fairplay.FairPlay();
        final HapPairing hapPairing;

        byte[] sessionKey;
        byte[] audioInitializationVector;
        TimingClient timingClient;
        PtpTimingReceiver ptpTimingReceiver;
        MirrorStreamReceiver mirrorReceiver;
        AudioStreamReceiver audioReceiver;
        BufferedAudioStreamReceiver bufferedAudioReceiver;
        MediaDataControlReceiver mediaDataControlReceiver;
        MediaRemoteDataStreamReceiver mediaRemoteDataStreamReceiver;
        AirPlayKeepAliveReceiver keepAliveReceiver;
        long mirrorStreamId;
        long mirrorStreamConnectionId;
        long mediaRemoteStreamId;
        long mediaRemoteStreamConnectionId;
        long audioStreamId;
        long audioStreamConnectionId;
        long audioBufferSize;
        long audioFormat;
        /** True when the sender selected the modern streamConnections audio layout. */
        boolean audioUsesStreamConnections;
        /** AirPlay sends this as a list of connection dictionaries on modern clients. */
        boolean audioStreamConnectionsList;
        /** Whether the mirror stream used the list-of-dictionaries layout. */
        boolean mirrorStreamConnectionsList;
        float audioVolumeDb = -15.0f;
        /** Volume before a mute or duck operation; AirPlay sends later changes against this value. */
        float unmutedVolumeDb = -15.0f;
        /** Whether the sender currently asks us to mute the media stream. */
        boolean muted;
        /** Whether the sender currently asks us to duck the media stream. */
        boolean ducked;
        /** Ducking target relative to the normal stream volume, in dB. */
        float duckVolumeDb = -20.0f;
        NowPlayingInfo nowPlayingInfo;
        /** Sender-declared MediaRemote command numbers; null means not advertised yet. */
        Set<Integer> senderSupportedMediaRemoteCommands;
        /** Sender application identity from updateMRNowPlayingClient. */
        MediaRemoteClient nowPlayingClient;
        /** Native HomePod/iOS control discovery flags from session SETUP. */
        boolean senderSupportsRelay;
        boolean multiSelectAirPlay;
        boolean announcedClient;
        volatile boolean recorded;
        boolean ptpSession;
        /** Last sender supplied PTP peer list (array for SETPEERS or dictionaries for SETPEERSX). */
        Object timingPeers;
        long anchorRate;
        long anchorRtpTime;
        long anchorNetworkTimeSeconds;
        long anchorNetworkTimeFraction;
        long anchorNetworkTimeId;
        final PtpClockMapper ptpClockMapper = new PtpClockMapper();
        volatile boolean closed;

        Connection(Socket socket) {
            this.socket = socket;
            this.peerAddress = socket.getInetAddress();
            this.remoteAddress = socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
            this.pairing = new LegacyPairing(configuration.identitySeed);
            this.hapPairing = hapPairingFor(peerAddress);
        }

        /** Only the current RTSP owner may control the active media session. */
        private boolean isStreamingOwner() {
            synchronized (AirPlayServer.this) {
                return streamingConnection == this && !closed;
            }
        }

        void run() {
            ReceiverLog.i(TAG, "Connection from " + remoteAddress);
            try {
                InputStream in = new BufferedInputStream(socket.getInputStream());
                OutputStream out = new BufferedOutputStream(socket.getOutputStream());
                while (!closed) {
                    ControlMessage request = ControlMessage.read(in);
                    if (request == null) {
                        break;
                    }
                    long requestReceivedTimestamp = System.nanoTime() / 1000000L;
                    ControlMessage.Response response = new ControlMessage.Response();
                    try {
                        handle(request, response);
                    } catch (Exception | OutOfMemoryError error) {
                        ReceiverLog.e(TAG, "Failed to handle " + request.method + " " + request.path, error);
                        response.status(500, "Internal Server Error");
                    }
                    boolean rtsp = request.protocol.startsWith("RTSP");
                    if (rtsp) {
                        response.headers.put("Server", "AirTunes/" + ReceiverConfiguration.SOURCE_VERSION);
                        String sequence = request.header("CSeq");
                        if (sequence != null) {
                            response.headers.put("CSeq", sequence);
                        }
                        // Controllers correlate RECORD/FLUSH/TEARDOWN with the
                        // token returned during SETUP. Pairing requests are not
                        // part of the media session.
                        if (recorded || request.method.equals("SETUP")
                                || request.method.equals("RECORD")
                                || request.header("Session") != null) {
                            response.headers.put("Session", sessionIdentifier);
                        }
                    }
                    // AirPlay uses these receiver-clock timestamps to establish its
                    // PTP timeline mapping. Send them from the first /info response so
                    // the sender can correlate the clock before SETUP negotiates PTP.
                    response.headers.put("X-Apple-RequestReceivedTimestamp",
                            Long.toString(requestReceivedTimestamp));
                    long processingTime = Math.max(0L,
                            System.nanoTime() / 1000000L - requestReceivedTimestamp);
                    response.headers.put("X-Apple-ProcessingTime", Long.toString(processingTime));
                    response.write(out, request.protocol);
                    if (request.method.equals("RECORD")) {
                        // The sender must receive RECORD 200 before the first
                        // event-channel updateInfo message.
                        sendEventInfoIfRecorded();
                    }
                    if (response.closeAfterSending) {
                        break;
                    }
                    byte[][] hapKeys = hapPairing.consumeSessionKeys();
                    if (hapKeys != null) {
                        in = new HapFrameInputStream(in, hapKeys[1]);
                        out = new HapFrameOutputStream(out, hapKeys[0]);
                        ReceiverLog.i(TAG, remoteAddress + " switched to HAP encrypted control");
                    }
                }
            } catch (IOException | RuntimeException error) {
                if (!closed) {
                    ReceiverLog.i(TAG, "Connection " + remoteAddress + " ended: " + error);
                }
            } finally {
                close();
            }
        }

        void close() {
            if (closed) {
                return;
            }
            closed = true;
            closeEventSocket();
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            boolean wasStreaming = stopStreams();
            clearCachedPhotos();
            if (releaseStreaming(this) || wasStreaming) {
                listener.onClientDisconnected();
            }
            ReceiverLog.i(TAG, "Connection from " + remoteAddress + " closed");
        }

        synchronized void replaceEventSocket(Socket replacement) {
            Socket previous = eventSocket;
            eventSocket = replacement;
            eventOutput = null;
            eventSequence = 0;
            eventInfoSent = false;
            if (previous != null && previous != replacement) {
                try {
                    previous.close();
                } catch (IOException ignored) {
                }
            }
        }

        boolean acceptsPeer(InetAddress address) {
            return peerAddress == null || peerAddress.equals(address);
        }

        synchronized boolean ownsEventSocket(Socket candidate) {
            return eventSocket == candidate;
        }

        synchronized void setEventOutput(Socket owner, OutputStream output) {
            if (eventSocket == owner) {
                eventOutput = output;
                // The initial updateInfo is CSeq 0. Subsequent receiver initiated
                // commands use monotonically increasing values starting at 1.
                eventSequence = 1;
            }
        }

        /** Sends the mandatory post-RECORD system info update once per event socket. */
        synchronized void sendEventInfoIfRecorded() throws IOException {
            if (!recorded || eventInfoSent || eventOutput == null || eventSocket == null || closed) {
                return;
            }
            sendEventInfo(eventOutput, this);
            eventInfoSent = true;
        }

        /** Requests a fresh IDR frame after the display surface is recreated. */
        synchronized void sendEventCommand(String type) {
            if (eventOutput == null || eventSocket == null || closed) {
                return;
            }
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("type", type);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("CSeq", Integer.toString(eventSequence++));
            headers.put("Content-Type", "application/x-apple-binary-plist");
            try {
                ControlMessage.writeRequest(eventOutput, "POST", "/command", "RTSP/1.0", headers,
                        BinaryPropertyList.write(command));
            } catch (IOException error) {
                ReceiverLog.w(TAG, "AirPlay event command failed: " + type, error);
                closeEventSocket();
            }
        }

        /** Sends a receiver initiated AirPlay 2 MediaRemote command to the sender. */
        synchronized void sendMediaRemoteCommand(int commandNumber) {
            if (eventOutput == null || eventSocket == null || closed) {
                ReceiverLog.d(TAG, "AirPlay remote command dropped without event channel: " + commandNumber);
                return;
            }
            if (senderSupportedMediaRemoteCommands != null
                    && !senderSupportedMediaRemoteCommands.contains(commandNumber)) {
                ReceiverLog.d(TAG, "AirPlay remote command not advertised by sender: " + commandNumber);
                return;
            }
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("type", "sendMediaRemoteCommand");
            command.put("modernMediaRemoteCommand", (long) commandNumber);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("CSeq", Integer.toString(eventSequence++));
            headers.put("Content-Type", "application/x-apple-binary-plist");
            try {
                ControlMessage.writeRequest(eventOutput, "POST", "/command", "RTSP/1.0", headers,
                        BinaryPropertyList.write(command));
            } catch (IOException error) {
                ReceiverLog.w(TAG, "AirPlay remote command failed: " + commandNumber, error);
                closeEventSocket();
            }
        }

        synchronized void clearEventSocket(Socket candidate) {
            if (eventSocket == candidate) {
                eventSocket = null;
                eventOutput = null;
                eventSequence = 0;
                eventInfoSent = false;
            }
        }

        void closeEventSocket() {
            Socket current;
            synchronized (this) {
                current = eventSocket;
                eventSocket = null;
                eventOutput = null;
                eventSequence = 0;
                eventInfoSent = false;
            }
            if (current != null) {
                try {
                    current.close();
                } catch (IOException ignored) {
                }
            }
        }

        /** Stops every stream this connection started. Returns true when any was running. */
        synchronized boolean stopStreams() {
            boolean any = false;
            if (mirrorReceiver != null) {
                mirrorReceiver.stop();
                mirrorReceiver = null;
                listener.onMirroringStopped();
                any = true;
            }
            if (audioReceiver != null) {
                audioReceiver.stop();
                audioReceiver = null;
                listener.onAudioStopped();
                any = true;
            }
            if (bufferedAudioReceiver != null) {
                bufferedAudioReceiver.stop();
                bufferedAudioReceiver = null;
                listener.onAudioStopped();
                any = true;
            }
            stopMediaDataControl();
            stopMediaRemoteDataStream();
            if (keepAliveReceiver != null) {
                keepAliveReceiver.stop();
                keepAliveReceiver = null;
            }
            mediaRemoteStreamId = 0;
            mediaRemoteStreamConnectionId = 0;
            if (audioReceiver == null && bufferedAudioReceiver == null) {
                audioUsesStreamConnections = false;
                audioStreamConnectionsList = false;
                audioStreamId = 0;
                audioBufferSize = 0;
                audioFormat = 0;
                audioStreamConnectionId = 0;
            }
            if (mirrorReceiver == null) {
                mirrorStreamConnectionsList = false;
                mirrorStreamConnectionId = 0;
            }
            if (timingClient != null) {
                timingClient.stop();
                timingClient = null;
            }
            if (ptpTimingReceiver != null) {
                ptpTimingReceiver.stop();
                ptpTimingReceiver = null;
            }
            return any;
        }

        private void handle(ControlMessage request, ControlMessage.Response response) throws Exception {
            String method = request.method;
            String path = request.path;
            if (!path.equals("/feedback") && !method.equals("GET_PARAMETER")) {
                ReceiverLog.i(TAG, remoteAddress + " " + method + " " + path + " (" + request.body.length + " bytes)"
                        + describeStreams(request));
            }
            if (request.protocol.startsWith("RTSP") && request.header("CSeq") != null && !method.equals("RECORD")) {
                response.header("Audio-Jack-Status", "connected; type=digital");
            }

            if (method.equals("GET") && path.startsWith("/info")) {
                response.body("application/x-apple-binary-plist", BinaryPropertyList.write(info(request)));
            } else if (method.equals("POST") && path.equals("/pair-setup")) {
                if (isHapTlv(request)) {
                    hapPairing.setPin(ensurePairingPin());
                    byte[] pairingResponse = hapPairing.handlePairSetup(request.body,
                            "4".equals(request.header("X-Apple-HKP")));
                    response.body("application/pairing+tlv8", pairingResponse);
                    if (hapPairing.consumePairingComplete() || hapPairingResponseHasError(pairingResponse)) {
                        clearPairingPin();
                    }
                } else {
                    if (request.body.length != 32) {
                        ReceiverLog.w(TAG, "pair-setup with " + request.body.length
                                + " bytes (legacy PIN pairing uses /pair-setup-pin)");
                    }
                    response.body("application/octet-stream", pairing.pairSetup());
                }
            } else if (method.equals("POST") && path.equals("/pair-pin-start")) {
                // AirPlay clients use this endpoint before normal HAP pairing to
                // Ask the receiver to show a fresh PIN. The old AirPlay flow
                // closes this short bootstrap connection before SRP begins.
                beginLegacyPinPairing();
                ReceiverLog.i(TAG, "AirPlay pair-pin-start acknowledged");
                response.closeAfterSending = true;
            } else if (method.equals("POST") && path.equals("/pair-setup-pin")) {
                if (!isBinaryPlist(request)) {
                    response.status(400, "Bad Request");
                    response.closeAfterSending = true;
                } else {
                    LegacyPinPairing.Result result = handleLegacyPinPairing(
                            BinaryPropertyList.parseDictionary(request.body));
                    if (result.failed || result.response == null) {
                        response.status(470, "Connection Authorization Required");
                        response.closeAfterSending = true;
                    } else {
                        response.body("application/x-apple-binary-plist",
                                BinaryPropertyList.write(result.response));
                        if (result.complete) {
                            ReceiverLog.i(TAG, remoteAddress + " completed legacy PIN pairing");
                        }
                    }
                }
            } else if (method.equals("POST") && path.equals("/auth-setup")) {
                // AirPlay 2 senders may probe the optional MFi-SAP step before
                // HAP SETUP. The receiver does not require MFi certificates;
                // acknowledging the request keeps the normal HAP session alive.
                response.body("application/octet-stream", new byte[0]);
            } else if (method.equals("POST") && path.equals("/pair-verify")) {
                if (isHapTlv(request)) {
                    response.body("application/pairing+tlv8", hapPairing.handlePairVerify(request.body));
                } else {
                    byte[] reply = pairing.pairVerify(request.body);
                    if (request.body.length > 0 && request.body[0] == 0 && !pairing.isVerified()) {
                        response.status(470, "Connection Authorization Required");
                        response.closeAfterSending = true;
                    }
                    response.body("application/octet-stream", reply);
                }
            } else if (method.equals("POST") && path.equals("/fp-setup")) {
                byte[] reply = fairPlay.setup(request.body);
                if (reply == null) {
                    ReceiverLog.w(TAG, "Unsupported FairPlay request of " + request.body.length + " bytes, type "
                            + (request.body.length > 4 ? request.body[4] : -1));
                    response.status(501, "Not Implemented");
                } else {
                    response.body("application/octet-stream", reply);
                }
            } else if (method.equals("OPTIONS")) {
                response.header("Public", "SETUP, RECORD, FLUSH, FLUSHBUFFERED, TEARDOWN, OPTIONS, "
                        + "GET_PARAMETER, SET_PARAMETER, SETPEERS, SETPEERSX, SETRATE, GETANCHOR, "
                        + "SETRATEANCHORTIME, "
                        + "SETMAGICCOOKIE");
            } else if (method.equals("SETPEERS")) {
                handleSetPeers(request, false);
            } else if (method.equals("SETPEERSX")) {
                handleSetPeers(request, true);
            } else if (method.equals("SETRATE")) {
                handleSetRate(request, response);
            } else if (method.equals("GETANCHOR")) {
                handleGetAnchor(response);
            } else if (method.equals("SETRATEANCHORTIME")) {
                handleSetRateAnchorTime(request, response);
            } else if (method.equals("SETUP")) {
                setup(request, response);
            } else if (method.equals("RECORD")) {
                recorded = true;
                // Native AirPlay 2 PTP sessions use the receiver's actual
                // clock mapping; the legacy profile keeps its historical
                // 250 ms latency announcement.
                response.header("Audio-Latency", ptpSession ? "0" : "11025");
                response.header("Audio-Jack-Status", "connected; type=analog");
            } else if (method.equals("GET_PARAMETER")) {
                String text = new String(request.body, ASCII);
                if (text.toLowerCase(Locale.US).contains("volume")) {
                    response.body("text/parameters",
                            String.format(Locale.US, "volume: %.6f\r\n", audioVolumeDb).getBytes(ASCII));
                }
            } else if (method.equals("SET_PARAMETER")) {
                setParameter(request);
            } else if (method.equals("FLUSH")) {
                int firstSequence = flushSequence(request.header("RTP-Info"));
                synchronized (this) {
                    if (audioReceiver != null) {
                        if (firstSequence >= 0) {
                            audioReceiver.flush(firstSequence);
                        } else {
                            audioReceiver.flush();
                        }
                    }
                    if (bufferedAudioReceiver != null) {
                        bufferedAudioReceiver.flush();
                    }
                }
                listener.onAudioFlush();
            } else if (method.equals("FLUSHBUFFERED")) {
                // Buffered AirPlay audio uses a separate TCP stream and has its own
                // sequence range. The renderer queue must still be flushed immediately;
                // the receiver then accepts the next framed packet as the new head.
                synchronized (this) {
                    if (bufferedAudioReceiver != null) {
                        int sequence = bufferedFlushSequence(request);
                        if (sequence >= 0) {
                            bufferedAudioReceiver.flush(sequence);
                        } else {
                            long timestamp = bufferedFlushTimestamp(request);
                            if (timestamp >= 0) {
                                bufferedAudioReceiver.flushTimestamp(timestamp);
                            } else {
                                bufferedAudioReceiver.flush();
                            }
                        }
                    }
                }
                listener.onAudioFlush();
            } else if (method.equals("TEARDOWN")) {
                teardown(request);
            } else if (method.equals("POST") && (path.equals("/feedback") || path.equals("/audioMode"))) {
                // AirPlay 2 feedback is also a stream inventory.  Returning the active
                // descriptors lets the sender keep its RTP/control ports in sync after a
                // reconnect or a packet loss recovery cycle.
                if (path.equals("/feedback")) {
                    response.body("application/x-apple-binary-plist", BinaryPropertyList.write(activeStreams()));
                }
            } else if (method.equals("POST") && path.equals("/command")) {
                // Native AirPlay 2 senders may carry MediaRemote metadata and
                // playback state on the encrypted RTSP connection instead of
                // the separate event socket.
                handleCommand(BinaryPropertyList.parseDictionary(request.body));
            } else if (method.equals("SETMAGICCOOKIE")) {
                // iOS 17 sends this RTSP keep-alive before the next feedback request.
                // The cookie is opaque to a receiver, so a normal 200 response is enough.
            } else if (method.equals("POST") && path.equals("/play")) {
                handleVideoPlay(request);
            } else if (method.equals("POST") && path.equals("/stop")) {
                // Some AirPlay 2 senders use /stop before TEARDOWN. Release native
                // audio and mirroring sockets here so the next sender can claim them.
                if (isStreamingOwner()) {
                    stopStreams();
                    listener.onVideoUrlStopped();
                    listener.onPhotoStopped();
                    clearCachedPhotos();
                }
            } else if (method.equals("POST") && path.equals("/rate")) {
                if (isStreamingOwner()) handleVideoRate(request);
            } else if (method.equals("POST") && path.equals("/scrub")) {
                if (isStreamingOwner()) handleVideoScrub(request);
            } else if (method.equals("POST") && path.equals("/reverse")) {
                response.status(101, "Switching Protocols");
                response.header("Upgrade", "PTTH/1.0");
                response.header("Connection", "Upgrade");
            } else if (method.equals("GET") && path.equals("/server-info")) {
                response.body("text/x-apple-plist+xml", serverInfoXml().getBytes(Charset.forName("UTF-8")));
            } else if (method.equals("GET") && path.equals("/playback-info")) {
                // AirPlay URL senders probe this endpoint before POST /play.  A
                // ready response keeps Safari and native media clients from
                // treating the receiver as an unavailable player.
                response.body("text/x-apple-plist+xml", playbackInfoXml().getBytes(Charset.forName("UTF-8")));
            } else if (method.equals("GET") && path.equals("/slideshow-features")) {
                response.body("text/x-apple-plist+xml", ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<plist version=\"1.0\"><dict><key>themes</key><array/></dict></plist>\n").getBytes(ASCII));
            } else if (method.equals("PUT") && path.startsWith("/photo")) {
                String action = request.header("X-Apple-AssetAction");
                String assetKey = request.header("X-Apple-AssetKey");
                if ("cacheOnly".equals(action)) {
                    // Photo caching is a two-step AirPlay operation: the sender uploads
                    // the JPEG once, then asks us to display it later by asset key.
                    cachePhoto(assetKey, request.body);
                } else if ("displayCached".equals(action)) {
                    byte[] cached = cachedPhoto(assetKey);
                    if (cached == null) {
                        response.status(412, "Precondition Failed");
                    } else {
                        claimStreaming(this);
                        listener.onPhoto(cached);
                    }
                } else if (request.body.length > 0) {
                    claimStreaming(this);
                    listener.onPhoto(request.body);
                }
            } else {
                ReceiverLog.i(TAG, "Unhandled request " + method + " " + path + " " + request.protocol);
                response.status(request.protocol.startsWith("RTSP") ? 200 : 404,
                        request.protocol.startsWith("RTSP") ? "OK" : "Not Found");
            }
        }

        private void handleVideoPlay(ControlMessage request) {
            String url = null;
            double startPosition = 0.0;
            boolean relativePosition = true;
            Map<String, String> mediaHeaders = new LinkedHashMap<>();
            String contentType = request.header("Content-Type");
            if (contentType != null && contentType.contains("apple-binary-plist") && request.body.length > 0) {
                Map<String, Object> body = BinaryPropertyList.parseDictionary(request.body);
                url = stringValue(body.get("Content-Location"), null);
                if (url == null) {
                    url = stringValue(body.get("HLS-Content-Location"), null);
                }
                Object position = body.get("Start-Position");
                if (!(position instanceof Number)) {
                    position = body.get("Start-Position-Seconds");
                    relativePosition = false;
                }
                if (position instanceof Number) {
                    startPosition = ((Number) position).doubleValue();
                }
                addAirPlayHeaders(mediaHeaders, body);
            } else {
                String text = new String(request.body, ASCII);
                url = parameterValue(text, "Content-Location");
                if (url == null) {
                    // Safari and several third-party senders use the HLS
                    // spelling in their text/parameters body rather than the
                    // binary plist form.
                    url = parameterValue(text, "HLS-Content-Location");
                }
                if (url == null) {
                    url = request.header("content-location");
                }
                if (url == null) {
                    url = request.header("hls-content-location");
                }
                String position = parameterValue(text, "Start-Position");
                if (position == null) {
                    position = request.header("start-position");
                }
                try {
                    startPosition = position == null ? 0.0 : Double.parseDouble(position);
                } catch (NumberFormatException ignored) {
                    startPosition = 0.0;
                }
                addAirPlayHeaderLines(mediaHeaders, text);
            }
            addAirPlayHeader(mediaHeaders, "User-Agent", request.header("user-agent"));
            addAirPlayHeader(mediaHeaders, "Referer", request.header("referer"));
            addAirPlayHeader(mediaHeaders, "Cookie", request.header("cookie"));
            addAirPlayHeader(mediaHeaders, "Authorization", request.header("authorization"));
            addAirPlayHeader(mediaHeaders, "Accept", request.header("accept"));
            addAirPlayHeader(mediaHeaders, "Accept-Language", request.header("accept-language"));
            addAirPlayHeader(mediaHeaders, "Origin", request.header("origin"));
            addAirPlayHeader(mediaHeaders, "Range", request.header("range"));
            if (url != null && url.length() > 0) {
                listener.onVideoUrl(url, Math.max(0.0, startPosition), relativePosition, mediaHeaders);
            } else {
                ReceiverLog.w(TAG, "AirPlay /play did not contain Content-Location");
            }
        }

        private void addAirPlayHeaders(Map<String, String> headers, Map<String, Object> body) {
            if (body == null) {
                return;
            }
            addAirPlayHeader(headers, "User-Agent", body.get("User-Agent"));
            addAirPlayHeader(headers, "User-Agent", body.get("user-agent"));
            addAirPlayHeader(headers, "Referer", body.get("Referer"));
            addAirPlayHeader(headers, "Referer", body.get("referrer"));
            addAirPlayHeader(headers, "Cookie", body.get("Cookie"));
            addAirPlayHeader(headers, "Authorization", body.get("Authorization"));
            addAirPlayHeader(headers, "Accept", body.get("Accept"));
            addAirPlayHeader(headers, "Accept-Language", body.get("Accept-Language"));
            Object nested = body.get("headers");
            if (nested instanceof Map) {
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) nested).entrySet()) {
                    addAirPlayHeader(headers, canonicalAirPlayHeader(entry.getKey()), entry.getValue());
                }
            } else if (nested != null) {
                addAirPlayHeaderLines(headers, String.valueOf(nested));
            }
        }

        private void addAirPlayHeaderLines(Map<String, String> headers, String text) {
            if (text == null) {
                return;
            }
            String[] lines = text.split("[\\r\\n;]+");
            for (String line : lines) {
                int colon = line.indexOf(':');
                int equals = line.indexOf('=');
                int separator = colon > 0 ? colon : equals;
                if (separator <= 0) {
                    continue;
                }
                addAirPlayHeader(headers, canonicalAirPlayHeader(line.substring(0, separator)),
                        line.substring(separator + 1).trim());
            }
        }

        private String canonicalAirPlayHeader(Object rawName) {
            if (rawName == null) {
                return null;
            }
            String name = String.valueOf(rawName).trim().toLowerCase(Locale.US).replace('_', '-');
            if ("user-agent".equals(name) || "useragent".equals(name) || "ua".equals(name)) {
                return "User-Agent";
            }
            if ("referer".equals(name) || "referrer".equals(name)) {
                return "Referer";
            }
            if ("cookie".equals(name)) {
                return "Cookie";
            }
            if ("authorization".equals(name)) {
                return "Authorization";
            }
            if ("accept".equals(name)) {
                return "Accept";
            }
            if ("accept-language".equals(name)) {
                return "Accept-Language";
            }
            if ("origin".equals(name)) {
                return "Origin";
            }
            if ("range".equals(name)) {
                return "Range";
            }
            return null;
        }

        private void addAirPlayHeader(Map<String, String> headers, String name, Object value) {
            if (name != null && value != null && String.valueOf(value).trim().length() > 0
                    && !headers.containsKey(name)) {
                headers.put(name, String.valueOf(value).trim());
            }
        }

        private void handleVideoRate(ControlMessage request) {
            String text = new String(request.body, ASCII);
            String value = parameterValue(text, "rate");
            try {
                listener.onVideoUrlRate(Float.parseFloat(value));
            } catch (Exception ignored) {
                ReceiverLog.w(TAG, "Bad AirPlay rate parameter: " + text);
            }
        }

        private void handleVideoScrub(ControlMessage request) {
            String text = new String(request.body, ASCII);
            String value = parameterValue(text, "timestamp");
            if (value == null) {
                value = parameterValue(text, "position");
            }
            try {
                listener.onVideoUrlScrub(Double.parseDouble(value));
            } catch (Exception ignored) {
                ReceiverLog.w(TAG, "Bad AirPlay scrub parameter: " + text);
            }
        }

        /**
         * Stores the sender's current PTP peer view.  The peer list is advisory for this
         * receiver: the media sockets already use the sender supplied ports, while retaining
         * the plist lets a later SETUP keep the same clock identity and makes reconnects
         * observable in the log.
         */
        private void handleSetPeers(ControlMessage request, boolean extended) {
            if (request.body.length == 0) {
                return;
            }
            try {
                Object value = BinaryPropertyList.parse(request.body);
                synchronized (this) {
                    timingPeers = value;
                }
                ReceiverLog.i(TAG, "AirPlay " + (extended ? "SETPEERSX" : "SETPEERS")
                        + " received " + describePeerValue(value));
            } catch (RuntimeException error) {
                ReceiverLog.w(TAG, "Ignoring malformed AirPlay "
                        + (extended ? "SETPEERSX" : "SETPEERS") + " body", error);
            }
        }

        /** Applies the PTP rate/anchor metadata used by buffered AirPlay 2 senders. */
        private void handleSetRateAnchorTime(ControlMessage request, ControlMessage.Response response) {
            if (request.body.length == 0) {
                return;
            }
            try {
                Map<String, Object> body = BinaryPropertyList.parseDictionary(request.body);
                Map<String, Object> bufferedAnchor = null;
                synchronized (this) {
                    anchorRate = longValue(body.get("rate"));
                    anchorRtpTime = longValue(body.get("rtpTime"));
                    anchorNetworkTimeSeconds = longValue(body.get("networkTimeSecs"));
                    anchorNetworkTimeFraction = longValue(body.get("networkTimeFrac"));
                    Object timelineId = body.get("networkTimeTimelineID");
                    if (timelineId == null) {
                        timelineId = body.get("networkTimeId");
                    }
                    anchorNetworkTimeId = longValue(timelineId);
                    if (bufferedAudioReceiver != null && (anchorRate == 0L || anchorRate == 1L)) {
                        bufferedAnchor = bufferedAudioReceiver.setRateAnchor(anchorRtpTime, anchorNetworkTimeSeconds,
                                anchorNetworkTimeFraction, anchorNetworkTimeId, (int) anchorRate);
                    }
                }
                if (bufferedAnchor != null) {
                    response.body("application/x-apple-binary-plist", BinaryPropertyList.write(bufferedAnchor));
                }
                ReceiverLog.i(TAG, "AirPlay SETRATEANCHORTIME rate=" + anchorRate
                        + " rtpTime=" + anchorRtpTime + " networkTime="
                        + anchorNetworkTimeSeconds + "." + anchorNetworkTimeFraction);
                if (anchorRate == 0L || anchorRate == 1L) {
                    Long mappedTime = ptpClockMapper.toLocalMonotonicNanos64(anchorNetworkTimeId,
                            anchorNetworkTimeSeconds, anchorNetworkTimeFraction);
                    long localAnchorNanos = mappedTime != null ? mappedTime : System.nanoTime();
                    listener.onAudioRateAnchor((float) anchorRate, anchorRtpTime, localAnchorNanos);
                    ReceiverLog.i(TAG, "AirPlay audio anchor uses "
                            + (mappedTime != null ? "PTP estimate" : "RTSP arrival fallback"));
                }
            } catch (RuntimeException error) {
                ReceiverLog.w(TAG, "Ignoring malformed AirPlay SETRATEANCHORTIME body", error);
            }
        }

        /** Handles the buffered audio clock handshake used by newer Apple senders. */
        private void handleSetRate(ControlMessage request, ControlMessage.Response response) {
            Map<String, Object> body = request.body.length == 0
                    ? new LinkedHashMap<String, Object>()
                    : BinaryPropertyList.parseDictionary(request.body);
            int rate = longValue(body.get("rate")) == 0L ? 0 : 1;
            long rtpTime = body.containsKey("rtpTime") ? longValue(body.get("rtpTime")) : -1L;
            Map<String, Object> anchor = null;
            synchronized (this) {
                if (bufferedAudioReceiver != null) {
                    anchor = bufferedAudioReceiver.setRate(rtpTime, rate);
                }
            }
            if (anchor != null) {
                response.body("application/x-apple-binary-plist", BinaryPropertyList.write(anchor));
                listener.onAudioRateAnchor(rate, longValue(anchor.get("rtpTime")), System.nanoTime());
            } else {
                // Realtime AirPlay senders use SETRATE as a simple play/pause command.
                listener.onAudioRate(rate);
            }
        }

        /** Returns the current type 103 playback anchor, when one has been established. */
        private void handleGetAnchor(ControlMessage.Response response) {
            Map<String, Object> anchor = null;
            synchronized (this) {
                if (bufferedAudioReceiver != null) {
                    anchor = bufferedAudioReceiver.anchor();
                }
            }
            if (anchor != null) {
                response.body("application/x-apple-binary-plist", BinaryPropertyList.write(anchor));
            }
        }

        private String describePeerValue(Object value) {
            if (value instanceof List) {
                return "peers=" + ((List<?>) value).size();
            }
            if (value instanceof Map) {
                return "peer=" + ((Map<?, ?>) value).keySet();
            }
            return "value=" + String.valueOf(value);
        }

        /** HAP reports a rejected PIN/proof in the TLV8 ERROR field. */
        private boolean hapPairingResponseHasError(byte[] response) {
            try {
                return HapTlv8.decode(response).containsKey(HapTlv8.ERROR);
            } catch (RuntimeException error) {
                ReceiverLog.w(TAG, "Unable to inspect HAP pairing response", error);
                return false;
            }
        }

        private void handleEvent(ControlMessage request) {
            if (!request.method.equals("POST") || !request.path.equals("/command")
                    || request.body.length == 0) {
                return;
            }
            try {
                Map<String, Object> command = BinaryPropertyList.parseDictionary(request.body);
                handleCommand(command);
            } catch (RuntimeException error) {
                ReceiverLog.w(TAG, "Invalid AirPlay event command", error);
            }
        }

        private void handleCommand(Map<String, Object> command) {
            try {
                String type = stringValue(command.get("type"), "");
                if ("updateTimingPeerInfo".equals(type)) {
                    Object value = command.get("value");
                    if (value instanceof Map) {
                        long clockId = longValue(((Map<?, ?>) value).get("ClockID"));
                        if (clockId != 0) {
                            ptpClockMapper.updateTimeline(clockId);
                            ReceiverLog.i(TAG, "AirPlay event selected PTP timeline " + clockId);
                        }
                    }
                    return;
                }
                if ("dvlc".equals(type)) {
                    handleDynamicVolume(command);
                    return;
                }
                if ("changeRelativeVolume".equals(type)) {
                    handleRelativeVolume(command);
                    return;
                }
                if ("mute".equals(type)) {
                    muteAudio();
                    return;
                }
                if ("unmute".equals(type)) {
                    unmuteAudio();
                    return;
                }
                if ("duckAudio".equals(type)) {
                    duckAudio(command);
                    return;
                }
                if ("unduckAudio".equals(type)) {
                    unduckAudio(command);
                    return;
                }
                if ("fadeAudio".equals(type)) {
                    handleDynamicVolume(command);
                    return;
                }
                if ("updateInfo".equals(type)) {
                    // Display capabilities may be refreshed after RECORD. The
                    // receiver's display is fixed, but the event still needs a
                    // successful response to keep the encrypted channel alive.
                    ReceiverLog.i(TAG, "AirPlay event updateInfo");
                    return;
                }
                if ("updateMRNowPlayingInfo".equals(type)) {
                    nowPlayingInfo = AirPlayMetadata.parseMediaRemote(command, nowPlayingInfo);
                    listener.onNowPlaying(nowPlayingInfo);
                    return;
                }
                if ("updateMRSupportedCommands".equals(type)) {
                    updateSupportedMediaRemoteCommands(command);
                    return;
                }
                if ("updateMRNowPlayingClient".equals(type)) {
                    updateMediaRemoteClient(command);
                    return;
                }
                if ("updateMRPlaybackState".equals(type)) {
                    nowPlayingInfo = AirPlayMetadata.parseMediaRemote(command, nowPlayingInfo);
                    listener.onNowPlaying(nowPlayingInfo);
                    int playbackState = mediaRemotePlaybackState(command);
                    if (playbackState == 3) {
                        stopRemotePlayback();
                    } else if (playbackState == 1 || playbackState == 2 || playbackState == 4) {
                        applyPlaybackRateToActiveMedia(playbackState == 1 ? 1.0f : 0.0f);
                    } else if (nowPlayingInfo != null) {
                        // Older senders omit mrPlaybackState and only include
                        // playbackRate in the now-playing payload.
                        applyPlaybackRateToActiveMedia(nowPlayingInfo.playbackRate);
                    }
                    return;
                }
                if (!"sendMediaRemoteCommand".equals(type)) {
                    return;
                }
                String value = stringValue(command.get("value"), "");
                Object modernCommand = command.get("modernMediaRemoteCommand");
                if (modernCommand instanceof Number) {
                    switch ((int) ((Number) modernCommand).longValue()) {
                        case 0: value = "play"; break;
                        case 1: value = "paus"; break;
                        case 2: value = "plps"; break;
                        case 3: value = "stop"; break;
                        case 4: value = "nitm"; break;
                        case 5: value = "pitm"; break;
                        default: value = ""; break;
                    }
                }
                boolean nativeAudio = hasNativeAudioStream();
                if ("play".equals(value)) {
                    updateLocalPlaybackRate(1.0f);
                    if (nativeAudio) {
                        listener.onAudioRate(1.0f);
                    } else {
                        listener.onVideoUrlRate(1.0f);
                    }
                } else if ("paus".equals(value)) {
                    updateLocalPlaybackRate(0.0f);
                    if (nativeAudio) {
                        listener.onAudioRate(0.0f);
                    } else {
                        listener.onVideoUrlRate(0.0f);
                    }
                } else if ("plps".equals(value)) {
                    float nextRate = nowPlayingInfo != null
                            && nowPlayingInfo.playbackRate > 0.0f ? 0.0f : 1.0f;
                    updateLocalPlaybackRate(nextRate);
                    if (nativeAudio) {
                        listener.onAudioRate(nextRate);
                    } else {
                        listener.onVideoUrlRate(nextRate);
                    }
                } else if ("spos".equals(value)) {
                    Object params = command.get("params");
                    if (params instanceof Map) {
                        Object position = ((Map<?, ?>) params).get("kMRMediaRemoteOptionPlaybackPosition");
                        if (position instanceof Number) {
                            double seconds = ((Number) position).doubleValue();
                            updateLocalPlaybackPosition(seconds);
                            if (nativeAudio) {
                                listener.onAudioSeek(seconds);
                            } else {
                                listener.onVideoUrlScrub(seconds);
                            }
                        }
                    }
                } else if ("skpf".equals(value) || "skpb".equals(value)) {
                    Object params = command.get("params");
                    Object interval = params instanceof Map
                            ? ((Map<?, ?>) params).get("kMRMediaRemoteOptionSkipInterval") : null;
                    if (interval instanceof Number) {
                        double delta = Math.max(0.0, ((Number) interval).doubleValue());
                        if ("skpb".equals(value)) delta = -delta;
                        handleRelativeSeek(delta, nativeAudio);
                    }
                } else if ("nitm".equals(value) || "pitm".equals(value)) {
                    // Track queues belong to the sender. There is no local queue for
                    // AirPlay URL/native audio sessions, but accepting the command keeps
                    // the Apple remote channel synchronized instead of dropping it.
                    ReceiverLog.i(TAG, "AirPlay track command " + value + " has no local queue");
                } else if ("stop".equals(value)) {
                    stopRemotePlayback();
                }
            } catch (RuntimeException error) {
                ReceiverLog.w(TAG, "Invalid AirPlay MediaRemote command", error);
            }
        }

        /** Handles the volume update emitted when the sender changes its output volume. */
        private void handleDynamicVolume(Map<String, Object> command) {
            Double value = commandNumber(command, "value", "volume", "dB", "db");
            if (value == null) {
                ReceiverLog.w(TAG, "AirPlay volume command has no numeric value: " + command.keySet());
                return;
            }
            float db = volumeValueToDb(value.doubleValue());
            synchronized (this) {
                unmutedVolumeDb = clampVolumeDb(db);
                muted = false;
                audioVolumeDb = effectiveVolumeDb();
            }
            notifyVolumeChanged();
            ReceiverLog.i(TAG, "AirPlay " + command.get("type") + " volume=" + audioVolumeDb + " dB");
        }

        /** Applies a relative volume change while preserving the current mute/duck state. */
        private void handleRelativeVolume(Map<String, Object> command) {
            Double value = commandNumber(command, "value", "volume", "delta", "relativeVolume");
            if (value == null) {
                ReceiverLog.w(TAG, "AirPlay relative volume command has no numeric value");
                return;
            }
            synchronized (this) {
                unmutedVolumeDb = clampVolumeDb(unmutedVolumeDb + value.floatValue());
                audioVolumeDb = effectiveVolumeDb();
            }
            notifyVolumeChanged();
            ReceiverLog.i(TAG, "AirPlay relative volume=" + value + " -> " + audioVolumeDb + " dB");
        }

        private void muteAudio() {
            synchronized (this) {
                muted = true;
                audioVolumeDb = -144.0f;
            }
            notifyVolumeChanged();
            ReceiverLog.i(TAG, "AirPlay mute");
        }

        private void unmuteAudio() {
            synchronized (this) {
                muted = false;
                audioVolumeDb = effectiveVolumeDb();
            }
            notifyVolumeChanged();
            ReceiverLog.i(TAG, "AirPlay unmute volume=" + audioVolumeDb + " dB");
        }

        /** Applies navigation or assistant ducking as a relative attenuation in dB. */
        private void duckAudio(Map<String, Object> command) {
            Double value = commandNumber(command, "volume", "value", "dB", "db");
            synchronized (this) {
                if (!ducked) {
                    ducked = true;
                    duckVolumeDb = value == null ? -20.0f : duckValueToDb(value.doubleValue());
                } else if (value != null) {
                    duckVolumeDb = duckValueToDb(value.doubleValue());
                }
                audioVolumeDb = effectiveVolumeDb();
            }
            notifyVolumeChanged();
            ReceiverLog.i(TAG, "AirPlay duck volume=" + audioVolumeDb + " dB durationMs="
                    + commandNumber(command, "durationMs"));
        }

        private void unduckAudio(Map<String, Object> command) {
            synchronized (this) {
                ducked = false;
                audioVolumeDb = effectiveVolumeDb();
            }
            notifyVolumeChanged();
            ReceiverLog.i(TAG, "AirPlay unduck volume=" + audioVolumeDb + " dB durationMs="
                    + commandNumber(command, "durationMs"));
        }

        private float effectiveVolumeDb() {
            if (muted) {
                return -144.0f;
            }
            return clampVolumeDb(ducked ? unmutedVolumeDb + duckVolumeDb : unmutedVolumeDb);
        }

        /** Updates the local audio path and the subscribed AirPlay 2 MRP client. */
        private void notifyVolumeChanged() {
            listener.onVolume(audioVolumeDb);
            MediaRemoteDataStreamReceiver remote = mediaRemoteDataStreamReceiver;
            if (remote != null) {
                float normalized = audioVolumeDb <= -143.9f
                        ? 0.0f : (float) Math.pow(10.0, audioVolumeDb / 20.0);
                remote.notifyVolumeChanged(normalized);
            }
        }

        private float clampVolumeDb(float value) {
            return Math.max(-144.0f, Math.min(0.0f, value));
        }

        /** Converts the sender's volume field, accepting either AirPlay dB or linear form. */
        private float volumeValueToDb(double value) {
            if (value <= 0.0 || value > 1.0) {
                return (float) value;
            }
            return (float) (20.0 * Math.log10(value));
        }

        /** Ducking uses dB in current Apple senders, with a linear 0..1 fallback. */
        private float duckValueToDb(double value) {
            if (value > 0.0 && value <= 1.0) {
                return (float) (20.0 * Math.log10(value));
            }
            return (float) value;
        }

        private Double commandNumber(Map<String, Object> command, String... names) {
            Object value;
            for (String name : names) {
                value = command.get(name);
                if (value instanceof Number) {
                    return ((Number) value).doubleValue();
                }
            }
            Object params = command.get("params");
            if (params instanceof Map) {
                Map<?, ?> values = (Map<?, ?>) params;
                for (String name : names) {
                    value = values.get(name);
                    if (value instanceof Number) {
                        return ((Number) value).doubleValue();
                    }
                }
                Object nested = values.get("params");
                if (nested instanceof Map) {
                    values = (Map<?, ?>) nested;
                    for (String name : names) {
                        value = values.get(name);
                        if (value instanceof Number) {
                            return ((Number) value).doubleValue();
                        }
                    }
                }
            }
            return null;
        }

        /** Stores the sender's enabled MediaRemote command numbers from its plist update. */
        private void updateSupportedMediaRemoteCommands(Map<String, Object> command) {
            Object params = command.get("params");
            if (!(params instanceof Map)) {
                return;
            }
            Object values = ((Map<?, ?>) params).get("mrSupportedCommandsFromSender");
            if (!(values instanceof List)) {
                return;
            }
            Set<Integer> supported = new HashSet<>();
            for (Object item : (List<?>) values) {
                Map<?, ?> info = null;
                if (item instanceof Map) {
                    info = (Map<?, ?>) item;
                } else if (item instanceof byte[]) {
                    try {
                        info = BinaryPropertyList.parseDictionary((byte[]) item);
                    } catch (RuntimeException error) {
                        ReceiverLog.w(TAG, "Ignoring malformed MediaRemote command descriptor", error);
                    }
                }
                if (info == null) {
                    continue;
                }
                Object commandNumber = info.get("kCommandInfoCommandKey");
                Object enabled = info.get("kCommandInfoEnabledKey");
                if (commandNumber instanceof Number
                        && (!(enabled instanceof Boolean) || ((Boolean) enabled).booleanValue())) {
                    supported.add(((Number) commandNumber).intValue());
                }
            }
            senderSupportedMediaRemoteCommands = supported;
            ReceiverLog.i(TAG, "AirPlay sender MediaRemote commands=" + supported);
        }

        /** Decodes and retains the sender's MediaRemote application identity. */
        private void updateMediaRemoteClient(Map<String, Object> command) {
            Object params = command.get("params");
            if (!(params instanceof Map)) {
                return;
            }
            Object serialized = ((Map<?, ?>) params).get("mrNowPlayingClient");
            if (!(serialized instanceof byte[])) {
                return;
            }
            try {
                nowPlayingClient = MediaRemoteClient.parse((byte[]) serialized);
                ReceiverLog.i(TAG, "AirPlay MediaRemote client=" + nowPlayingClient.summary());
            } catch (IllegalArgumentException error) {
                ReceiverLog.w(TAG, "Ignoring malformed updateMRNowPlayingClient", error);
            }
        }

        /** Applies commands received over the AirPlay 2 type 130 MRP channel. */
        private void handleMediaRemoteCommand(int command, Double positionSeconds,
                Double skipIntervalSeconds, Float volume) {
            try {
                if (volume != null) {
                    float normalized = Math.max(0.0f, Math.min(1.0f, volume.floatValue()));
                    float db = normalized <= 0.0001f
                            ? -144.0f : (float) (20.0 * Math.log10(normalized));
                    boolean wasMuted;
                    synchronized (this) {
                        wasMuted = muted;
                        unmutedVolumeDb = clampVolumeDb(db);
                        muted = false;
                        audioVolumeDb = effectiveVolumeDb();
                    }
                    notifyVolumeChanged();
                    if (wasMuted) {
                        MediaRemoteDataStreamReceiver remote = mediaRemoteDataStreamReceiver;
                        if (remote != null) {
                            remote.notifyMuteChanged(false);
                        }
                    }
                    return;
                }
                boolean nativeAudio = hasNativeAudioStream();
                switch (command) {
                    case 1: // Play
                        updateLocalPlaybackRate(1.0f);
                        if (nativeAudio) listener.onAudioRate(1.0f);
                        else listener.onVideoUrlRate(1.0f);
                        break;
                    case 2: // Pause
                        updateLocalPlaybackRate(0.0f);
                        if (nativeAudio) listener.onAudioRate(0.0f);
                        else listener.onVideoUrlRate(0.0f);
                        break;
                    case 3: // TogglePlayPause
                        float nextRate = nowPlayingInfo != null
                                && nowPlayingInfo.playbackRate > 0.0f ? 0.0f : 1.0f;
                        updateLocalPlaybackRate(nextRate);
                        if (nativeAudio) {
                            listener.onAudioRate(nextRate);
                        } else {
                            listener.onVideoUrlRate(nextRate);
                        }
                        break;
                    case 4: // Stop
                        stopRemotePlayback();
                        break;
                    case 45: // SeekToPlaybackPosition
                        if (positionSeconds != null) {
                            double position = Math.max(0.0, positionSeconds);
                            updateLocalPlaybackPosition(position);
                            seekPlayback(position, nativeAudio);
                        }
                        break;
                    case 13: // Rewind15Seconds
                    case 14: // FastForward15Seconds
                    case 15: // Rewind30Seconds
                    case 16: // FastForward30Seconds
                    case 18: // SkipForward
                    case 19: // SkipBackward
                        double delta;
                        if (command == 13 || command == 15 || command == 14 || command == 16) {
                            delta = command == 13 ? -15.0 : command == 15 ? -30.0
                                    : command == 14 ? 15.0 : 30.0;
                        } else {
                            delta = skipIntervalSeconds == null ? 0.0 : skipIntervalSeconds;
                            if (command == 19) delta = -delta;
                        }
                        if (positionSeconds != null) {
                            updateLocalPlaybackPosition(Math.max(0.0, positionSeconds));
                            seekPlayback(Math.max(0.0, positionSeconds), nativeAudio);
                        } else if (delta != 0.0) {
                            handleRelativeSeek(delta, nativeAudio);
                        }
                        break;
                    case 5: // NextTrack
                    case 6: // PreviousTrack
                        // The sender owns the playback queue. A receiver without a local
                        // queue acknowledges the command and leaves the current stream intact.
                        ReceiverLog.i(TAG, "AirPlay track command " + command + " has no local queue");
                        break;
                    default:
                        ReceiverLog.d(TAG, "Ignoring unsupported MediaRemote command " + command);
                        break;
                }
            } catch (RuntimeException error) {
                ReceiverLog.w(TAG, "Invalid AirPlay MediaRemote data command", error);
            }
        }

        private void seekPlayback(double seconds, boolean nativeAudio) {
            if (nativeAudio) {
                listener.onAudioSeek(seconds);
            } else {
                listener.onVideoUrlScrub(seconds);
            }
        }

        /** Applies a sender playback state to whichever local media path is active. */
        private void applyPlaybackRateToActiveMedia(float rate) {
            updateLocalPlaybackRate(rate);
            if (hasNativeAudioStream()) {
                listener.onAudioRate(rate);
            } else {
                listener.onVideoUrlRate(rate);
            }
        }

        /** Stops native audio, URL playback and still images for an explicit sender stop. */
        private void stopRemotePlayback() {
            updateLocalPlaybackRate(0.0f);
            stopStreams();
            listener.onVideoUrlStopped();
            listener.onPhotoStopped();
            clearCachedPhotos();
        }

        /** Reads the MediaRemote playback state from either supported plist nesting shape. */
        private int mediaRemotePlaybackState(Map<String, Object> command) {
            Object params = command.get("params");
            if (!(params instanceof Map)) {
                return -1;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> outer = (Map<String, Object>) params;
            Object nested = outer.get("params");
            @SuppressWarnings("unchecked")
            Map<String, Object> values = nested instanceof Map
                    ? (Map<String, Object>) nested : outer;
            Object state = values.get("mrPlaybackState");
            if (!(state instanceof Number)) {
                state = values.get("playbackState");
            }
            return state instanceof Number ? ((Number) state).intValue() : -1;
        }

        private void updateLocalPlaybackRate(float rate) {
            if (nowPlayingInfo != null && nowPlayingInfo.playbackRate != rate) {
                nowPlayingInfo = nowPlayingInfo.withPlayback(nowPlayingInfo.durationSeconds,
                        nowPlayingInfo.elapsedSeconds, rate);
                listener.onNowPlaying(nowPlayingInfo);
            }
        }

        private void updateLocalPlaybackPosition(double seconds) {
            if (nowPlayingInfo != null) {
                double position = Math.max(0.0, seconds);
                if (nowPlayingInfo.durationSeconds > 0.0) {
                    position = Math.min(nowPlayingInfo.durationSeconds, position);
                }
                nowPlayingInfo = nowPlayingInfo.withPlayback(nowPlayingInfo.durationSeconds,
                        position, nowPlayingInfo.playbackRate);
                listener.onNowPlaying(nowPlayingInfo);
            }
        }

        private void handleRelativeSeek(double deltaSeconds, boolean nativeAudio) {
            double current = nowPlayingInfo == null ? 0.0 : nowPlayingInfo.elapsedSeconds;
            double duration = nowPlayingInfo == null ? 0.0 : nowPlayingInfo.durationSeconds;
            double target = Math.max(0.0, current + deltaSeconds);
            if (duration > 0.0) {
                target = Math.min(duration, target);
            }
            updateLocalPlaybackPosition(target);
            seekPlayback(target, nativeAudio);
        }

        private synchronized boolean hasNativeAudioStream() {
            return audioReceiver != null || bufferedAudioReceiver != null;
        }

        private String parameterValue(String text, String name) {
            String[] lines = text.split("\\r?\\n");
            for (String line : lines) {
                int colon = line.indexOf(':');
                if (colon > 0 && name.equalsIgnoreCase(line.substring(0, colon).trim())) {
                    return line.substring(colon + 1).trim();
                }
            }
            return null;
        }

        private Map<String, Object> info(ControlMessage request) {
            String qualifier = null;
            String contentType = request.header("Content-Type");
            if (contentType != null && contentType.contains("apple-binary-plist") && request.body.length > 0) {
                Object list = BinaryPropertyList.parseDictionary(request.body).get("qualifier");
                if (list instanceof List && !((List<?>) list).isEmpty()) {
                    qualifier = String.valueOf(((List<?>) list).get(0));
                }
            }
            if ("txtAirPlay".equals(qualifier)) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("txtAirPlay", airPlayTxtRecord);
                return info;
            } else if ("txtRAOP".equals(qualifier)) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("txtRAOP", raopTxtRecord);
                return info;
            }

            return receiverInfo(request.header("CSeq") != null);
        }

        /** Full receiver information used by GET /info and combined control SETUP. */
        private Map<String, Object> receiverInfo(boolean detailed) {
            Map<String, Object> info = new LinkedHashMap<>();
            String deviceIdentifier = configuration.deviceIdentifierText(true);
            info.put("deviceID", deviceIdentifier);
            info.put("macAddress", deviceIdentifier);
            info.put("pk", LegacyPairing.publicKeyForSeed(configuration.identitySeed));
            info.put("features", ReceiverConfiguration.FEATURES);
            info.put("name", configuration.name);
            info.put("pi", configuration.pairingIdentifier());
            info.put("vv", 2L);
            info.put("statusFlags", 68L);
            info.put("keepAliveLowPower", Boolean.TRUE);
            info.put("sourceVersion", ReceiverConfiguration.SOURCE_VERSION);
            info.put("keepAliveSendStatsAsBody", Boolean.TRUE);
            info.put("model", ReceiverConfiguration.MODEL);
            if (!detailed) {
                return info;
            }
            info.put("initialVolume", -15.0);
            // These fields are part of the post-RECORD updateInfo shape used by
            // current iOS/macOS senders. They describe the same receiver
            // capabilities already advertised in /info and keep the event
            // channel handshake from being mistaken for an incomplete update.
            info.put("psi", configuration.displayIdentifier());
            info.put("protocolVersion", "1.1");
            info.put("volumeControlType", 4L);
            info.put("canRecordScreenStream", Boolean.FALSE);
            info.put("hasUDPMirroringSupport", Boolean.TRUE);
            info.put("screenDemoMode", Boolean.FALSE);
            info.put("playbackCapabilities", new LinkedHashMap<String, Object>());
            @SuppressWarnings("unchecked")
            Map<String, Object> playbackCapabilities = (Map<String, Object>) info.get("playbackCapabilities");
            playbackCapabilities.put("supportsInterstitials", Boolean.TRUE);
            playbackCapabilities.put("supportsFPSSecureStop", Boolean.TRUE);
            playbackCapabilities.put("supportsUIForAudioOnlyContent", Boolean.TRUE);
            info.put("supportedFormats", new LinkedHashMap<String, Object>());
            @SuppressWarnings("unchecked")
            Map<String, Object> supportedFormats = (Map<String, Object>) info.get("supportedFormats");
            supportedFormats.put("lowLatencyAudioStream", 0L);
            supportedFormats.put("screenStream", 0x01450000L);
            supportedFormats.put("audioStream", 0x01450000L);
            supportedFormats.put("bufferStream", 0x00E00000L);
            info.put("txtAirPlay", airPlayTxtRecord);
            info.put("featuresEx", ReceiverConfiguration.FEATURES_TEXT);

            List<Object> latencies = new ArrayList<>();
            for (long type : new long[]{100, 101}) {
                Map<String, Object> latency = new LinkedHashMap<>();
                latency.put("type", type);
                latency.put("inputLatencyMicros", 0L);
                latency.put("audioType", "default");
                latency.put("outputLatencyMicros", Boolean.FALSE);
                latencies.add(latency);
            }
            info.put("audioLatencies", latencies);

            List<Object> formats = new ArrayList<>();
            for (long type : new long[]{100, 101}) {
                Map<String, Object> format = new LinkedHashMap<>();
                format.put("audioOutputFormats", 0x3fffffcL);
                format.put("type", type);
                format.put("audioInputFormats", 0x3fffffcL);
                formats.add(format);
            }
            info.put("audioFormats", formats);

            Map<String, Object> display = new LinkedHashMap<>();
            display.put("uuid", configuration.displayIdentifier());
            display.put("widthPhysical", 0L);
            display.put("heightPhysical", 0L);
            display.put("width", (long) configuration.displayWidth);
            display.put("height", (long) configuration.displayHeight);
            display.put("widthPixels", (long) configuration.displayWidth);
            display.put("heightPixels", (long) configuration.displayHeight);
            display.put("rotation", Boolean.FALSE);
            display.put("refreshRate", 1.0 / 60.0);
            display.put("maxFPS", (long) configuration.maximumFramesPerSecond);
            display.put("overscanned", Boolean.FALSE);
            display.put("features", 14L);
            List<Object> displays = new ArrayList<>();
            displays.add(display);
            info.put("displays", displays);
            return info;
        }

        private String serverInfoXml() {
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\"><dict>"
                    + "<key>deviceid</key><string>" + configuration.deviceIdentifierText(true) + "</string>"
                    + "<key>features</key><integer>" + ReceiverConfiguration.FEATURES + "</integer>"
                    + "<key>macAddress</key><string>" + configuration.deviceIdentifierText(true) + "</string>"
                    + "<key>model</key><string>" + ReceiverConfiguration.MODEL + "</string>"
                    + "<key>protovers</key><string>1.0</string>"
                    + "<key>srcvers</key><string>" + ReceiverConfiguration.SOURCE_VERSION + "</string>"
                    + "</dict></plist>\n";
        }

        private String playbackInfoXml() {
            double duration = nowPlayingInfo == null ? 0.0 : nowPlayingInfo.durationSeconds;
            double position = nowPlayingInfo == null ? 0.0 : nowPlayingInfo.elapsedSeconds;
            float rate = nowPlayingInfo == null ? 0.0f : nowPlayingInfo.playbackRate;
            String uuid = sessionIdentifier;
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
                    + "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\"><dict>"
                    + "<key>readyToPlay</key><true/>"
                    + "<key>uuid</key><string>" + uuid + "</string>"
                    + "<key>duration</key><real>" + Double.toString(duration) + "</real>"
                    + "<key>position</key><real>" + Double.toString(position) + "</real>"
                    + "<key>rate</key><real>" + Float.toString(rate) + "</real>"
                    + "<key>playbackBufferEmpty</key><false/>"
                    + "<key>playbackLikelyToKeepUp</key><true/>"
                    + "</dict></plist>\n";
        }

        private void setup(ControlMessage request, ControlMessage.Response response) throws Exception {
            Map<String, Object> body = BinaryPropertyList.parseDictionary(request.body);
            Map<String, Object> reply = new LinkedHashMap<>();
            if (body.get("senderSupportsRelay") instanceof Boolean) {
                senderSupportsRelay = ((Boolean) body.get("senderSupportsRelay")).booleanValue();
            }
            if (body.get("isMultiSelectAirPlay") instanceof Boolean) {
                multiSelectAirPlay = ((Boolean) body.get("isMultiSelectAirPlay")).booleanValue();
            }
            if (body.containsKey("senderSupportsRelay") || body.containsKey("isMultiSelectAirPlay")) {
                ReceiverLog.i(TAG, "AirPlay relay=" + senderSupportsRelay
                        + " multiSelect=" + multiSelectAirPlay);
            }
            // Native AirPlay 2 sends timingProtocol in the session SETUP and
            // omits it from the following stream SETUP.  Preserve the session
            // choice when the second request only contains streams[].
            if (body.containsKey("timingProtocol")) {
                String timingProtocol = stringValue(body.get("timingProtocol"), "");
                ptpSession = "PTP".equalsIgnoreCase(timingProtocol);
            }
            if (ptpSession && ptpTimingReceiver == null) {
                try {
                    ptpTimingReceiver = new PtpTimingReceiver(socket.getInetAddress(), clockIdentifier(),
                            ptpClockMapper);
                    ptpTimingReceiver.start();
                } catch (IOException error) {
                    // Android API 19 applications normally cannot bind ports
                    // below 1024. Keep the RTP 0xD7 fallback in that case.
                    ReceiverLog.i(TAG, "AirPlay gPTP unavailable; using RTP timing fallback: "
                            + error.getMessage());
                }
            }
            if (ptpSession) {
                // These headers are supplied by the RTSP connection loop from the
                // receiver's monotonic clock; they are not a shared PTP timestamp.
                // PTP sessions use timingPeerInfo; timingPort is the legacy NTP endpoint.
                reply.put("timingPort", 0L);
                Map<String, Object> peer = timingPeerInfo();
                reply.put("timingPeerInfo", peer);
                List<Object> peers = new ArrayList<>();
                peers.add(peer);
                reply.put("timingPeerList", peers);
            }

            if (body.get("ekey") instanceof byte[] && body.get("eiv") instanceof byte[]) {
                if (!fairPlay.isReady()) {
                    throw new IllegalStateException("SETUP before FairPlay handshake");
                }
                claimStreaming(this);
                stopStreams();
                byte[] fairPlayKey = fairPlay.decryptAesKey((byte[]) body.get("ekey"));
                byte[] pairingSecret = pairing.getSharedSecret();
                if (pairingSecret == null) {
                    pairingSecret = hapPairing.sharedSecret();
                }
                sessionKey = MediaKeys.sessionKey(fairPlayKey, pairingSecret);
                audioInitializationVector = (byte[]) body.get("eiv");

                String clientName = stringValue(body.get("name"), "AirPlay client");
                String clientModel = stringValue(body.get("model"), "");
                ReceiverLog.i(TAG, "Session from " + clientName + " (" + clientModel + "), timing protocol "
                        + body.get("timingProtocol") + ", pairing " + (pairingSecret != null));

                int clientTimingPort = (int) longValue(body.get("timingPort"));
                if (!ptpSession && clientTimingPort > 0) {
                    synchronized (this) {
                        timingClient = new TimingClient(socket.getInetAddress(), clientTimingPort);
                        timingClient.start();
                        reply.put("timingPort", (long) timingClient.localPort());
                    }
                }
                reply.put("eventPort", (long) eventPort());
                if (!announcedClient) {
                    announcedClient = true;
                    listener.onClientConnected(clientName, clientModel);
                }
            }

            if (!(body.get("streams") instanceof List)
                    && !(body.get("ekey") instanceof byte[] && body.get("eiv") instanceof byte[])) {
                claimStreaming(this);
                stopStreams();
                String clientName = stringValue(body.get("name"), "AirPlay client");
                String clientModel = stringValue(body.get("model"), "");
                int clientTimingPort = (int) longValue(body.get("timingPort"));
                if (!ptpSession && clientTimingPort > 0 && timingClient == null) {
                    timingClient = new TimingClient(socket.getInetAddress(), clientTimingPort);
                    timingClient.start();
                    reply.put("timingPort", (long) timingClient.localPort());
                }
                if (!announcedClient) {
                    announcedClient = true;
                    listener.onClientConnected(clientName, clientModel);
                }
            }

            Object streams = body.get("streams");
            if (!(streams instanceof List)) {
                // Native AirPlay 2 sends a session SETUP before the stream SETUP.
                reply.put("eventPort", (long) eventPort());
                if (Boolean.TRUE.equals(body.get("keepAliveLowPower"))) {
                    startKeepAlive(reply);
                }
                if (Boolean.TRUE.equals(body.get("combinedGetInfoWithControlSetup"))) {
                    // Modern iOS/macOS clients request the ordinary receiver info in
                    // the control SETUP response instead of issuing a second /info.
                    reply.put("info", receiverInfo(true));
                }
            }
            if (streams instanceof List) {
                // Native HAP stream SETUP may contain only `streams` and an
                // audio/video `shk`; it does not repeat the legacy ekey/eiv
                // pair. Claim the RTSP owner here so its event channel and
                // teardown lifecycle are attached to the same session.
                claimStreaming(this);
                boolean hasNativeAudioKey = false;
                for (Object item : (List<?>) streams) {
                    if (item instanceof Map && ((Map<?, ?>) item).get("shk") instanceof byte[]) {
                        hasNativeAudioKey = true;
                        break;
                    }
                }
                // HAP video SETUP may omit a second `shk`; the pair-verify or
                // transient SRP secret is already enough to derive its video key.
                if (sessionKey == null && hapPairing.sharedSecret() == null && !hasNativeAudioKey) {
                    throw new IllegalStateException("Stream SETUP before session SETUP");
                }
                List<Object> replyStreams = new ArrayList<>();
                for (Object item : (List<?>) streams) {
                    if (!(item instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> stream = (Map<String, Object>) item;
                    long type = longValue(stream.get("type"));
                    Map<String, Object> replyStream = new LinkedHashMap<>();
                    if (stream.get("streamConnectionID") != null) {
                        // Modern senders correlate the returned descriptor with
                        // this unsigned connection identifier, especially for
                        // HAP screen and audio streams.
                        replyStream.put("streamConnectionID", stream.get("streamConnectionID"));
                    }
                    if (type == 130) {
                        // AirPlay 2 remote control uses a dedicated encrypted
                        // MediaRemote data channel.  It is negotiated before
                        // media streams and has no RTP/control port pair.
                        long seed = longValue(stream.get("seed"));
                        byte[] secret = hapPairing.sharedSecret();
                        if (secret == null) {
                            throw new IllegalStateException("MediaRemote stream has no HAP shared secret");
                        }
                        synchronized (this) {
                            stopMediaRemoteDataStream();
                            mediaRemoteDataStreamReceiver = new MediaRemoteDataStreamReceiver(secret, seed,
                                    socket.getInetAddress(), configuration.name,
                                    configuration.displayIdentifier(), new MediaRemoteDataStreamReceiver.Listener() {
                                        @Override
                                        public void onCommand(int command, Double positionSeconds,
                                                Double skipIntervalSeconds, Float volume) {
                                            handleMediaRemoteCommand(command, positionSeconds,
                                                    skipIntervalSeconds, volume);
                                        }

                                        @Override
                                        public void onNowPlaying(NowPlayingInfo info) {
                                            nowPlayingInfo = info;
                                            listener.onNowPlaying(info);
                                        }

                                        @Override
                                        public float currentVolume() {
                                            return audioVolumeDb <= -143.9f
                                                    ? 0.0f : (float) Math.pow(10.0, audioVolumeDb / 20.0);
                                        }

                                        @Override
                                        public boolean isMuted() {
                                            return muted;
                                        }

                                        @Override
                                        public void onMuteChanged(boolean value) {
                                            muted = value;
                                            audioVolumeDb = effectiveVolumeDb();
                                            notifyVolumeChanged();
                                            MediaRemoteDataStreamReceiver remote = mediaRemoteDataStreamReceiver;
                                            if (remote != null) {
                                                remote.notifyMuteChanged(value);
                                            }
                                        }
                                    });
                            mediaRemoteDataStreamReceiver.start();
                        }
                        replyStream.put("type", 130L);
                        Object requestedStreamId = stream.get("streamID");
                        mediaRemoteStreamId = requestedStreamId instanceof Number
                                && ((Number) requestedStreamId).longValue() != 0L
                                ? ((Number) requestedStreamId).longValue() : 1L;
                        mediaRemoteStreamConnectionId = longValue(stream.get("streamConnectionID"));
                        replyStream.put("streamID", mediaRemoteStreamId);
                        replyStream.put("dataPort", (long) mediaRemoteDataStreamReceiver.port());
                        ReceiverLog.i(TAG, "MediaRemote stream on port "
                                + mediaRemoteDataStreamReceiver.port() + " seed=" + seed);
                    } else if (type == 110) {
                        mirrorStreamId = streamId(stream.get("streamID"));
                        Object requestedConnections = stream.get("streamConnections");
                        mirrorStreamConnectionsList = requestedConnections instanceof List;
                        long connectionIdentifier = longValue(stream.get("streamConnectionID"));
                        if (connectionIdentifier == 0) {
                            connectionIdentifier = mirrorStreamId;
                        }
                        mirrorStreamConnectionId = connectionIdentifier;
                        byte[] hapSecret = hapPairing.sharedSecret();
                        MediaKeys.MirrorDecryptor decryptor;
                        if (hapSecret != null) {
                            // HAP sessions use the pair-verify secret and a fresh
                            // ChaCha20-Poly1305 nonce for every video frame.
                            decryptor = new MediaKeys.MirrorDecryptor(
                                    hapSecret, connectionIdentifier, true);
                        } else {
                            // Legacy AirPlay keeps the existing continuous AES-CTR
                            // stream keyed by the FairPlay session key.
                            if (sessionKey == null) {
                                throw new IllegalStateException("Video stream has no usable key");
                            }
                            decryptor = new MediaKeys.MirrorDecryptor(
                                    sessionKey, connectionIdentifier);
                        }
                        synchronized (this) {
                            if (mirrorReceiver != null) mirrorReceiver.stop();
                            mirrorReceiver = new MirrorStreamReceiver(decryptor, listener,
                                    socket.getInetAddress());
                            mirrorReceiver.start();
                            replyStream.put("dataPort", (long) mirrorReceiver.localPort());
                        }
                        replyStream.put("type", 110L);
                        replyStream.put("streamID", mirrorStreamId);
                        replyStream.put("eventPort", (long) eventPort());
                        listener.onMirroringStarted();
                        ReceiverLog.i(TAG, "Mirroring stream on port " + replyStream.get("dataPort"));
                    } else if (type == 96 || type == 103) {
                        int compressionType = (int) longValue(stream.get("ct"));
                        int samplesPerFrame = (int) longValue(stream.get("spf"));
                        int sampleRate = (int) longValue(stream.get("sr"));
                        if (sampleRate <= 0) {
                            sampleRate = 44100;
                        }
                        boolean usingScreen = Boolean.TRUE.equals(stream.get("usingScreen"));
                        Object requestedConnections = stream.get("streamConnections");
                        audioUsesStreamConnections = hasStreamConnections(requestedConnections);
                        audioStreamConnectionsList = requestedConnections instanceof List;
                        int clientControlPort = streamPort(stream, "streamConnectionTypeRTCP", "controlPort");
                        Long mediaDataControlSeed = mediaDataControlSeed(stream);
                        audioStreamId = streamId(stream.get("streamID"));
                        audioStreamConnectionId = longValue(stream.get("streamConnectionID"));
                        audioBufferSize = longValue(stream.get("audioBufferSize"));
                        audioFormat = longValue(stream.get("audioFormat"));
                        ReceiverLog.i(TAG, "Audio stream ct=" + compressionType + " spf=" + samplesPerFrame
                                + " sr=" + sampleRate
                                + " audioFormat=0x" + Long.toHexString(longValue(stream.get("audioFormat")))
                                + " usingScreen=" + usingScreen + " isMedia=" + stream.get("isMedia"));
                        // Mirroring audio wants low latency; music tolerates a deeper reorder window.
                        int reorderWindow = (compressionType == 8) ? 6 : 24;
                        Object streamKey = stream.get("shk");
                        MediaKeys.AudioDecryptor decryptor;
                        Object streamIv = stream.get("shiv");
                        if (streamKey instanceof byte[] && streamIv instanceof byte[]
                                && ((byte[]) streamIv).length >= 16) {
                            // Some AirPlay 2 realtime streams still select AES-CBC and provide
                            // their own stream IV alongside shk.
                            decryptor = new MediaKeys.AudioDecryptor((byte[]) streamKey, (byte[]) streamIv);
                        } else if (streamKey instanceof byte[] && ((byte[]) streamKey).length >= 32) {
                            // Native AirPlay 2 ChaCha streams provide a 32-byte key and carry
                            // the nonce and authentication tag in every RTP packet.
                            decryptor = new MediaKeys.AudioDecryptor((byte[]) streamKey, true);
                        } else {
                            if (sessionKey == null || audioInitializationVector == null) {
                                throw new IllegalStateException("Audio stream has no usable key");
                            }
                            decryptor = new MediaKeys.AudioDecryptor(sessionKey, audioInitializationVector);
                        }
                        listener.onAudioStarted(compressionType, samplesPerFrame, sampleRate,
                                usingScreen || compressionType == 8);
                        synchronized (this) {
                            if (audioReceiver != null) audioReceiver.stop();
                            if (bufferedAudioReceiver != null) bufferedAudioReceiver.stop();
                            stopMediaDataControl();
                            if (type == 103) {
                                bufferedAudioReceiver = new BufferedAudioStreamReceiver(decryptor, listener,
                                        socket.getInetAddress(), ptpClockMapper);
                                bufferedAudioReceiver.start();
                                replyStream.put("dataPort", (long) bufferedAudioReceiver.dataPort());
                                replyStream.put("controlPort", (long) bufferedAudioReceiver.controlPort());
                                if (audioUsesStreamConnections) {
                                    addStreamConnections(replyStream, bufferedAudioReceiver.dataPort(),
                                            bufferedAudioReceiver.controlPort(), audioStreamConnectionsList);
                                    startMediaDataControl(mediaDataControlSeed, replyStream);
                                    replyStream.put("arrivalToRenderLatencyMs", 27L);
                                }
                                replyStream.put("eventPort", (long) eventPort());
                                replyStream.put("timingPort", ptpSession || timingClient == null
                                        ? 0L : (long) timingClient.localPort());
                                replyStream.put("streamID", audioStreamId);
                                replyStream.put("audioBufferSize", audioBufferSize);
                            } else {
                                audioReceiver = new AudioStreamReceiver(decryptor, listener, socket.getInetAddress(),
                                        clientControlPort, reorderWindow, ptpClockMapper, timingClient);
                                activateAudioReceiver(audioReceiver);
                                audioReceiver.start();
                                replyStream.put("dataPort", (long) audioReceiver.dataPort());
                                replyStream.put("controlPort", (long) audioReceiver.controlPort());
                                if (audioUsesStreamConnections) {
                                    addStreamConnections(replyStream, audioReceiver.dataPort(),
                                            audioReceiver.controlPort(), audioStreamConnectionsList);
                                    startMediaDataControl(mediaDataControlSeed, replyStream);
                                    replyStream.put("arrivalToRenderLatencyMs", 27L);
                                }
                                replyStream.put("eventPort", (long) eventPort());
                                replyStream.put("timingPort", ptpSession || timingClient == null
                                        ? 0L : (long) timingClient.localPort());
                            }
                        }
                        replyStream.put("streamID", audioStreamId);
                        replyStream.put("audioBufferSize", audioBufferSize);
                        replyStream.put("type", type);
                    } else {
                        ReceiverLog.w(TAG, "SETUP for unknown stream type " + type);
                        continue;
                    }
                    replyStreams.add(replyStream);
                }
                reply.put("streams", replyStreams);
            }
            response.body("application/x-apple-binary-plist", BinaryPropertyList.write(reply));
        }

        private void startKeepAlive(Map<String, Object> reply) throws IOException {
            if (keepAliveReceiver == null) {
                keepAliveReceiver = new AirPlayKeepAliveReceiver(socket.getInetAddress());
                keepAliveReceiver.start();
            }
            reply.put("keepAlivePort", (long) keepAliveReceiver.port());
        }

        /** Descriptors returned by AirPlay 2 POST /feedback. */
        private Map<String, Object> activeStreams() {
            Map<String, Object> result = new LinkedHashMap<>();
            List<Object> streams = new ArrayList<>();
            synchronized (this) {
                if (mirrorReceiver != null) {
                    Map<String, Object> stream = new LinkedHashMap<>();
                    stream.put("type", 110L);
                    stream.put("streamID", mirrorStreamId);
                    if (mirrorStreamConnectionId != 0) {
                        stream.put("streamConnectionID", mirrorStreamConnectionId);
                    }
                    stream.put("dataPort", (long) mirrorReceiver.localPort());
                    stream.put("eventPort", (long) eventPort());
                    // Modern AirPlay 2 senders read the nested connection map
                    // after a feedback/reconnect exchange.  Mirror data is a
                    // single TCP stream, so only the RTP connection is present.
                    addRtpStreamConnection(stream, mirrorReceiver.localPort(), mirrorStreamConnectionsList);
                    streams.add(stream);
                }
                if (audioReceiver != null) {
                    Map<String, Object> stream = new LinkedHashMap<>();
                    stream.put("type", 96L);
                    stream.put("streamID", audioStreamId);
                    if (audioStreamConnectionId != 0) {
                        stream.put("streamConnectionID", audioStreamConnectionId);
                    }
                    stream.put("dataPort", (long) audioReceiver.dataPort());
                    stream.put("controlPort", (long) audioReceiver.controlPort());
                    stream.put("eventPort", (long) eventPort());
                    stream.put("timingPort", ptpSession || timingClient == null
                            ? 0L : (long) timingClient.localPort());
                    if (audioUsesStreamConnections) {
                        addStreamConnections(stream, audioReceiver.dataPort(), audioReceiver.controlPort(),
                                audioStreamConnectionsList);
                        addMediaDataControlPort(stream);
                    }
                    stream.put("audioFormat", audioFormat);
                    stream.put("audioBufferSize", audioBufferSize);
                    streams.add(stream);
                }
                if (bufferedAudioReceiver != null) {
                    Map<String, Object> stream = new LinkedHashMap<>();
                    stream.put("type", 103L);
                    stream.put("streamID", audioStreamId);
                    if (audioStreamConnectionId != 0) {
                        stream.put("streamConnectionID", audioStreamConnectionId);
                    }
                    stream.put("dataPort", (long) bufferedAudioReceiver.dataPort());
                    stream.put("controlPort", (long) bufferedAudioReceiver.controlPort());
                    stream.put("eventPort", (long) eventPort());
                    stream.put("timingPort", ptpSession || timingClient == null
                            ? 0L : (long) timingClient.localPort());
                    if (audioUsesStreamConnections) {
                        addStreamConnections(stream, bufferedAudioReceiver.dataPort(),
                                bufferedAudioReceiver.controlPort(), audioStreamConnectionsList);
                        addMediaDataControlPort(stream);
                    }
                    stream.put("audioFormat", audioFormat);
                    stream.put("arrivalToRenderLatencyMs", 27L);
                    stream.put("audioBufferSize", audioBufferSize);
                    streams.add(stream);
                }
                if (mediaRemoteDataStreamReceiver != null) {
                    Map<String, Object> stream = new LinkedHashMap<>();
                    stream.put("type", 130L);
                    stream.put("streamID", mediaRemoteStreamId == 0 ? 1L : mediaRemoteStreamId);
                    if (mediaRemoteStreamConnectionId != 0) {
                        stream.put("streamConnectionID", mediaRemoteStreamConnectionId);
                    }
                    stream.put("dataPort", (long) mediaRemoteDataStreamReceiver.port());
                    streams.add(stream);
                }
            }
            // AirPlay feedback is a stream inventory. The empty inventory is
            // still significant and must be encoded as {streams: []}; an empty
            // plist dictionary makes some senders treat the session as stale.
            result.put("streams", streams);
            return result;
        }

        /** Stable PTP peer description for native AirPlay 2 control-first sessions. */
        private Map<String, Object> timingPeerInfo() {
            Map<String, Object> peer = new LinkedHashMap<>();
            peer.put("ID", configuration.pairingIdentifier());
            peer.put("ClockID", clockIdentifier());
            peer.put("DeviceType", 1L);
            List<Object> addresses = new ArrayList<>();
            addresses.add(socket.getLocalAddress().getHostAddress());
            peer.put("Addresses", addresses);
            peer.put("SupportsClockPortMatchingOverride", Boolean.TRUE);
            return peer;
        }

        private long clockIdentifier() {
            long value = 0x4d54474100000000L;
            for (int i = 0; i < Math.min(4, configuration.deviceIdentifier.length); i++) {
                value |= (configuration.deviceIdentifier[i] & 0xFFL) << (8 * (3 - i));
            }
            return value;
        }

        /** Reads a modern nested stream port, falling back to the flat field. */
        private int streamPort(Map<String, Object> stream, String connectionType, String flatKey) {
            Object connections = stream.get("streamConnections");
            Object descriptor = connectionDescriptor(connections, connectionType);
            if (descriptor instanceof Map) {
                long port = longValue(((Map<?, ?>) descriptor).get("streamConnectionKeyPort"));
                if (port > 0 && port <= 65535) {
                    return (int) port;
                }
            }
            long port = longValue(stream.get(flatKey));
            return port > 0 && port <= 65535 ? (int) port : 0;
        }

        /** Publishes both AirPlay 1 style and modern stream connection ports. */
        private void addStreamConnections(Map<String, Object> stream, int dataPort, int controlPort,
                boolean listForm) {
            Map<String, Object> rtp = new LinkedHashMap<>();
            rtp.put("streamConnectionKeyPort", (long) dataPort);
            Map<String, Object> rtcp = new LinkedHashMap<>();
            rtcp.put("streamConnectionKeyPort", (long) controlPort);
            if (listForm) {
                List<Object> connections = new ArrayList<>();
                Map<String, Object> rtpEntry = new LinkedHashMap<>();
                rtpEntry.put("streamConnectionTypeRTP", rtp);
                Map<String, Object> rtcpEntry = new LinkedHashMap<>();
                rtcpEntry.put("streamConnectionTypeRTCP", rtcp);
                connections.add(rtpEntry);
                connections.add(rtcpEntry);
                stream.put("streamConnections", connections);
            } else {
                Map<String, Object> connections = new LinkedHashMap<>();
                connections.put("streamConnectionTypeRTP", rtp);
                connections.put("streamConnectionTypeRTCP", rtcp);
                stream.put("streamConnections", connections);
            }
        }

        private Long mediaDataControlSeed(Map<String, Object> stream) {
            Object connections = stream.get("streamConnections");
            Object descriptor = connectionDescriptor(connections, "streamConnectionTypeMediaDataControl");
            if (!(descriptor instanceof Map)) {
                return null;
            }
            Object seed = ((Map<?, ?>) descriptor).get("streamConnectionKeyEncryptionSeed");
            return seed instanceof Number ? ((Number) seed).longValue() : null;
        }

        private void startMediaDataControl(Long seed, Map<String, Object> replyStream) {
            if (seed == null) {
                return;
            }
            if (mediaDataControlReceiver != null) {
                addMediaDataControlPort(replyStream);
                return;
            }
            byte[] secret = hapPairing.sharedSecret();
            if (secret == null) {
                ReceiverLog.w(TAG, "Ignoring MediaDataControl request without HAP shared secret");
                return;
            }
            try {
                mediaDataControlReceiver = new MediaDataControlReceiver(secret, seed.longValue(),
                        socket.getInetAddress());
                mediaDataControlReceiver.start();
                addMediaDataControlPort(replyStream);
            } catch (IOException error) {
                ReceiverLog.w(TAG, "Unable to start MediaDataControl", error);
            }
        }

        private void addMediaDataControlPort(Map<String, Object> stream) {
            if (mediaDataControlReceiver == null) {
                return;
            }
            Object connectionsValue = stream.get("streamConnections");
            if (!hasStreamConnections(connectionsValue)) {
                return;
            }
            Map<String, Object> mdc = new LinkedHashMap<>();
            mdc.put("streamConnectionKeyPort", (long) mediaDataControlReceiver.port());
            if (connectionsValue instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> connections = (Map<String, Object>) connectionsValue;
                connections.put("streamConnectionTypeMediaDataControl", mdc);
            } else {
                @SuppressWarnings("unchecked")
                List<Object> connections = (List<Object>) connectionsValue;
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("streamConnectionTypeMediaDataControl", mdc);
                connections.add(entry);
            }
        }

        private void stopMediaDataControl() {
            if (mediaDataControlReceiver != null) {
                mediaDataControlReceiver.stop();
                mediaDataControlReceiver = null;
            }
        }

        private void stopMediaRemoteDataStream() {
            if (mediaRemoteDataStreamReceiver != null) {
                mediaRemoteDataStreamReceiver.stop();
                mediaRemoteDataStreamReceiver = null;
            }
        }

        private void addRtpStreamConnection(Map<String, Object> stream, int dataPort, boolean listForm) {
            Map<String, Object> rtp = new LinkedHashMap<>();
            rtp.put("streamConnectionKeyPort", (long) dataPort);
            if (listForm) {
                List<Object> connections = new ArrayList<>();
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("streamConnectionTypeRTP", rtp);
                connections.add(entry);
                stream.put("streamConnections", connections);
            } else {
                Map<String, Object> connections = new LinkedHashMap<>();
                connections.put("streamConnectionTypeRTP", rtp);
                stream.put("streamConnections", connections);
            }
        }

        private boolean hasStreamConnections(Object connections) {
            return connections instanceof Map || connections instanceof List;
        }

        private Object connectionDescriptor(Object connections, String type) {
            if (connections instanceof Map) {
                return ((Map<?, ?>) connections).get(type);
            }
            if (connections instanceof List) {
                for (Object entry : (List<?>) connections) {
                    if (entry instanceof Map && ((Map<?, ?>) entry).containsKey(type)) {
                        return ((Map<?, ?>) entry).get(type);
                    }
                }
            }
            return null;
        }

        private long streamId(Object value) {
            long requested = longValue(value);
            if (requested != 0) {
                return requested;
            }
            return (System.nanoTime() ^ socket.getPort()) & 0xffffffffL;
        }

        private int bufferedFlushSequence(ControlMessage request) {
            if (request.body.length > 0) {
                try {
                    Map<String, Object> body = BinaryPropertyList.parseDictionary(request.body);
                    Object value = body.get("flushUntilSeq");
                    if (value instanceof Number) {
                        return ((Number) value).intValue() & 0x7FFFFF;
                    }
                } catch (RuntimeException error) {
                    ReceiverLog.d(TAG, "Ignoring malformed FLUSHBUFFERED body");
                }
            }
            String rtpInfo = request.header("rtp-info");
            if (rtpInfo != null) {
                long value = rtpInfoField(rtpInfo, "seq");
                if (value >= 0) {
                    return (int) value & 0x7FFFFF;
                }
            }
            return -1;
        }

        private long bufferedFlushTimestamp(ControlMessage request) {
            if (request.body.length > 0) {
                try {
                    Map<String, Object> body = BinaryPropertyList.parseDictionary(request.body);
                    Object value = body.get("flushUntilTS");
                    if (value instanceof Number) {
                        return ((Number) value).longValue() & 0xFFFFFFFFL;
                    }
                } catch (RuntimeException error) {
                    ReceiverLog.d(TAG, "Ignoring malformed buffered flush timestamp");
                }
            }
            String rtpInfo = request.header("rtp-info");
            if (rtpInfo != null) {
                long value = rtpInfoField(rtpInfo, "rtptime");
                if (value >= 0) {
                    return value & 0xFFFFFFFFL;
                }
            }
            return -1;
        }

        private long rtpInfoField(String text, String name) {
            for (String field : text.split("[;,]")) {
                int equals = field.indexOf('=');
                if (equals <= 0 || !name.equalsIgnoreCase(field.substring(0, equals).trim())) {
                    continue;
                }
                try {
                    return Long.parseLong(field.substring(equals + 1).trim());
                } catch (NumberFormatException error) {
                    return -1;
                }
            }
            return -1;
        }

        private int flushSequence(String rtpInfo) {
            if (rtpInfo == null) {
                return -1;
            }
            for (String field : rtpInfo.split("[;,]")) {
                int equals = field.indexOf('=');
                if (equals > 0 && "seq".equalsIgnoreCase(field.substring(0, equals).trim())) {
                    try {
                        return Integer.parseInt(field.substring(equals + 1).trim()) & 0xFFFF;
                    } catch (NumberFormatException error) {
                        ReceiverLog.w(TAG, "Ignoring malformed FLUSH RTP-Info sequence", error);
                        return -1;
                    }
                }
            }
            return -1;
        }

        private void setParameter(ControlMessage request) {
            String contentType = request.header("Content-Type");
            if (contentType == null) {
                return;
            }
            if (contentType.startsWith("text/parameters")) {
                String text = new String(request.body, ASCII).trim();
                String value = parameterValue(text, "volume");
                if (value != null) {
                    try {
                        audioVolumeDb = Math.max(-144.0f, Math.min(0.0f, Float.parseFloat(value)));
                        unmutedVolumeDb = audioVolumeDb;
                        muted = audioVolumeDb <= -143.9f;
                        notifyVolumeChanged();
                    } catch (NumberFormatException error) {
                        ReceiverLog.w(TAG, "Bad volume parameter: " + text);
                    }
                }
                NowPlayingInfo updated = AirPlayMetadata.parseTextParameters(text, nowPlayingInfo);
                if (updated != nowPlayingInfo) {
                    nowPlayingInfo = updated;
                    listener.onNowPlaying(nowPlayingInfo);
                }
            } else if (contentType.toLowerCase(Locale.US).contains("dmap-tagged")) {
                nowPlayingInfo = AirPlayMetadata.parseDmap(request.body);
                listener.onNowPlaying(nowPlayingInfo);
            } else if (contentType.toLowerCase(Locale.US).startsWith("image/")) {
                if (request.body.length > 0) {
                    NowPlayingInfo previous = nowPlayingInfo == null
                            ? new NowPlayingInfo(null, null, null, 0.0, 0.0, 1.0f, null, null)
                            : nowPlayingInfo;
                    nowPlayingInfo = previous.withArtwork(contentType, request.body);
                    listener.onNowPlaying(nowPlayingInfo);
                }
            }
        }

        private void teardown(ControlMessage request) {
            Map<String, Object> body = request.body.length == 0
                    ? new LinkedHashMap<String, Object>()
                    : BinaryPropertyList.parseDictionary(request.body);
            Object streams = body.get("streams");
            boolean teardownAudio = false;
            boolean teardownVideo = false;
            boolean teardownRemote = false;
            if (streams instanceof List) {
                for (Object item : (List<?>) streams) {
                    if (item instanceof Map) {
                        long type = longValue(((Map<?, ?>) item).get("type"));
                        teardownAudio |= type == 96 || type == 103;
                        teardownVideo |= type == 110;
                        teardownRemote |= type == 130;
                    }
                }
            } else {
                teardownAudio = true;
                teardownVideo = true;
                teardownRemote = true;
            }
            synchronized (this) {
                if (teardownAudio && audioReceiver != null) {
                    audioReceiver.stop();
                    audioReceiver = null;
                    listener.onAudioStopped();
                }
                if (teardownAudio && bufferedAudioReceiver != null) {
                    bufferedAudioReceiver.stop();
                    bufferedAudioReceiver = null;
                    listener.onAudioStopped();
                }
                if (teardownAudio) {
                    stopMediaDataControl();
                }
                if (teardownVideo && mirrorReceiver != null) {
                    mirrorReceiver.stop();
                    mirrorReceiver = null;
                    listener.onMirroringStopped();
                }
                if (teardownRemote) {
                    stopMediaRemoteDataStream();
                }
                if (audioReceiver == null && bufferedAudioReceiver == null && mirrorReceiver == null
                        && mediaRemoteDataStreamReceiver == null
                        && timingClient != null) {
                    timingClient.stop();
                    timingClient = null;
                }
                if (audioReceiver == null && bufferedAudioReceiver == null && mirrorReceiver == null
                        && mediaRemoteDataStreamReceiver == null
                        && ptpTimingReceiver != null) {
                    ptpTimingReceiver.stop();
                    ptpTimingReceiver = null;
                }
                if (audioReceiver == null && bufferedAudioReceiver == null) {
                    audioUsesStreamConnections = false;
                    audioStreamConnectionsList = false;
                    audioStreamId = 0;
                    audioBufferSize = 0;
                    audioFormat = 0;
                    audioStreamConnectionId = 0;
                }
                if (mirrorReceiver == null) {
                    mirrorStreamId = 0;
                    mirrorStreamConnectionsList = false;
                    mirrorStreamConnectionId = 0;
                }
                // The event channel belongs to the media session. Release it
                // after the last stream so stale encrypted commands cannot leak
                // into a later SETUP on the same RTSP connection.
                if (audioReceiver == null && bufferedAudioReceiver == null && mirrorReceiver == null
                        && mediaRemoteDataStreamReceiver == null) {
                    closeEventSocket();
                    if (keepAliveReceiver != null) {
                        keepAliveReceiver.stop();
                        keepAliveReceiver = null;
                    }
                    recorded = false;
                }
            }
        }

        private boolean isHapTlv(ControlMessage request) {
            String contentType = request.header("Content-Type");
            if (contentType != null && contentType.toLowerCase().contains("pairing+tlv8")) {
                return true;
            }
            byte[] body = request.body;
            if (body.length == 0 || body.length == 32) {
                return false;
            }
            try {
                return HapTlv8.decode(body).containsKey(HapTlv8.STATE);
            } catch (IllegalArgumentException error) {
                return false;
            }
        }

        private boolean isBinaryPlist(ControlMessage request) {
            String contentType = request.header("Content-Type");
            if (contentType == null || !contentType.toLowerCase(Locale.US).contains("apple-binary-plist")) {
                return false;
            }
            return request.body.length >= 8 && request.body[0] == 'b' && request.body[1] == 'p'
                    && request.body[2] == 'l' && request.body[3] == 'i'
                    && request.body[4] == 's' && request.body[5] == 't';
        }
    }

    /** Names the stream types in a SETUP or TEARDOWN body, for the log. */
    private static String describeStreams(ControlMessage request) {
        if (!(request.method.equals("SETUP") || request.method.equals("TEARDOWN")) || request.body.length == 0) {
            return "";
        }
        try {
            Map<String, Object> body = BinaryPropertyList.parseDictionary(request.body);
            StringBuilder text = new StringBuilder(" keys=").append(body.keySet());
            Object streams = body.get("streams");
            if (streams instanceof List) {
                text.append(" streams=");
                for (Object item : (List<?>) streams) {
                    if (item instanceof Map) text.append(((Map<?, ?>) item).get("type")).append(' ');
                }
            }
            return text.toString();
        } catch (RuntimeException error) {
            return " (unparsed body)";
        }
    }

    private static long longValue(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private static String stringValue(Object value, String fallback) {
        return value instanceof String ? (String) value : fallback;
    }
}
