package org.cosinus.launchertv.airplay.protocol;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AirPlay 2 type 130 MediaRemote data channel.
 *
 * <p>The channel is a sender initiated TCP connection. HAP framing protects the
 * stream and the decrypted payload contains 32 byte data headers followed by a
 * binary plist whose {@code params.data} value contains length prefixed MRP
 * protobuf messages. Only the small command subset needed by the launcher is
 * decoded here; unknown messages are acknowledged and ignored.</p>
 */
final class MediaRemoteDataStreamReceiver {

    interface Listener {
        void onCommand(int command, Double positionSeconds, Double skipIntervalSeconds, Float volume);

        void onNowPlaying(NowPlayingInfo info);

        float currentVolume();

        boolean isMuted();

        void onMuteChanged(boolean muted);
    }

    private static final String TAG = "AirPlayMediaRemote";
    private static final Charset ASCII = Charset.forName("US-ASCII");
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int HEADER_LENGTH = 32;
    private static final int MAXIMUM_MESSAGE = 1024 * 1024;
    private static final int MAXIMUM_PROTOBUF = 256 * 1024;

    private final ServerSocket server;
    private final InetAddress expectedPeer;
    private final byte[] readKey;
    private final byte[] writeKey;
    private final Listener listener;
    /** Stable receiver identity advertised to MRP clients. */
    private final String receiverIdentifier;
    private final String receiverName;
    private Thread acceptThread;
    private volatile Thread readerThread;
    private volatile Socket socket;
    private volatile HapFrameOutputStream outputStream;
    private volatile boolean running;
    private final Object outputLock = new Object();
    private final AtomicLong outboundSequence = new AtomicLong(1L);
    private NowPlayingInfo nowPlayingInfo;
    /** MRP clients opt into these notifications with CLIENT_UPDATES_CONFIG. */
    private volatile boolean volumeUpdatesEnabled = true;
    private volatile boolean outputDeviceUpdatesEnabled = true;
    /** Whether this receiver is currently selected in the output context. */
    private volatile boolean outputDeviceSelected = true;
    /** Last connection state reported by the sender (MRP Playing/Paused/Stopped). */
    private int playbackState = 2;
    /** Group identifier from ConfigureConnectionMessage, when the sender supplies one. */
    private volatile String mediaRemoteGroupId;

    MediaRemoteDataStreamReceiver(byte[] sharedSecret, long seed, InetAddress expectedPeer,
            String receiverName, String receiverIdentifier, Listener listener) throws IOException {
        if (sharedSecret == null) {
            throw new IllegalArgumentException("MediaRemote requires an HAP shared secret");
        }
        this.expectedPeer = expectedPeer;
        this.receiverName = receiverName == null || receiverName.length() == 0
                ? "MTGA LauncherTV" : receiverName;
        this.receiverIdentifier = receiverIdentifier == null || receiverIdentifier.length() == 0
                ? UUID.randomUUID().toString().toUpperCase() : receiverIdentifier;
        this.listener = listener;
        byte[][] keys = HapCrypto.mediaRemoteDataStreamKeys(sharedSecret, seed);
        // The sender writes with DataStream-Output and reads DataStream-Input.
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
        }, "AirPlayMediaRemoteAccept");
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
                    ReceiverLog.w(TAG, "Rejecting MediaRemote connection from "
                            + accepted.getInetAddress().getHostAddress());
                    accepted.close();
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
                }, "AirPlayMediaRemoteReader");
                readerThread.start();
                accepted = null;
            } catch (IOException error) {
                if (running) {
                    ReceiverLog.w(TAG, "MediaRemote accept failed", error);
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
        HapFrameOutputStream output = null;
        try {
            // A sender may reconnect the same RTSP session after a Wi-Fi
            // handover.  CLIENT_UPDATES_CONFIG belongs to the new DataStream
            // connection, so do not carry the previous connection's opt-out
            // flags into the new handshake.
            volumeUpdatesEnabled = true;
            outputDeviceUpdatesEnabled = true;
            outputDeviceSelected = true;
            InputStream rawIn = new BufferedInputStream(current.getInputStream());
            OutputStream rawOut = new BufferedOutputStream(current.getOutputStream());
            DataInputStream input = new DataInputStream(new HapFrameInputStream(rawIn, readKey));
            output = new HapFrameOutputStream(rawOut, writeKey);
            outputStream = output;
            while (running && socket == current) {
                byte[] header = readFully(input, HEADER_LENGTH);
                if (header == null) {
                    break;
                }
                long size = unsignedInt(header, 0);
                if (size < HEADER_LENGTH || size > MAXIMUM_MESSAGE) {
                    throw new IOException("Invalid MediaRemote frame size " + size);
                }
                byte[] payload = new byte[(int) size - HEADER_LENGTH];
                input.readFully(payload);
                String kind = new String(header, 4, 4, ASCII);
                String command = new String(header, 16, 4, ASCII);
                ReceiverLog.d(TAG, "MediaRemote " + kind + "/" + command
                        + " (" + payload.length + " bytes)");
                if ("sync".equals(kind)) {
                    byte[] replyPayload = handlePayload(payload);
                    // DataStream rply is an acknowledgement only. MRP business
                    // responses travel as a separate sync/comm frame, as in
                    // pyatv's reference DataStreamChannel.
                    synchronized (outputLock) {
                        writeReply(output, header);
                        if (replyPayload != null) {
                            writeDataMessage(output, replyPayload);
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException error) {
            if (running && socket == current) {
                ReceiverLog.i(TAG, "MediaRemote connection ended: " + error);
            }
        } finally {
            if (outputStream == output) {
                outputStream = null;
            }
            if (socket == current) {
                socket = null;
            }
            try {
                current.close();
            } catch (IOException ignored) {
            }
        }
    }

    private byte[] handlePayload(byte[] payload) {
        if (payload.length == 0) {
            return null;
        }
        Map<String, Object> envelope = BinaryPropertyList.parseDictionary(payload);
        Object params = envelope.get("params");
        if (!(params instanceof Map)) {
            return null;
        }
        Object data = ((Map<?, ?>) params).get("data");
        if (!(data instanceof byte[])) {
            return null;
        }
        byte[] messages = (byte[]) data;
        int offset = 0;
        ByteArrayOutputStream replies = new ByteArrayOutputStream();
        while (offset < messages.length) {
            Varint length;
            int nextOffset;
            int payloadOffset;
            // ConfigureConnectionMessage is sent unframed by some Apple
            // clients. It is type 120 (0x08, 0x78), while a length prefix of
            // 8 would point at a following protobuf whose first byte is also
            // 0x08. Restrict the compatibility path to the known type bytes.
            if ((messages[offset] & 0xFF) == 0x08
                    && offset + 1 < messages.length
                    && (messages[offset + 1] & 0xFF) == 0x78) {
                length = new Varint(messages.length - offset, messages.length);
                nextOffset = messages.length;
                payloadOffset = offset;
                if (length.value > MAXIMUM_PROTOBUF) {
                    throw new IllegalArgumentException("Unframed MediaRemote protobuf is too large");
                }
            } else {
                length = readVarint(messages, offset);
                if (length == null || length.value < 0 || length.value > MAXIMUM_PROTOBUF
                        || length.value > messages.length - length.nextOffset) {
                    throw new IllegalArgumentException("Invalid MediaRemote protobuf length");
                }
                nextOffset = length.nextOffset + (int) length.value;
                payloadOffset = length.nextOffset;
            }
            byte[] message = new byte[(int) length.value];
            System.arraycopy(messages, payloadOffset, message, 0, message.length);
            byte[] messageReply = parseProtocolMessage(message);
            int messageType = protocolType(message);
            // CLIENT_UPDATES_CONFIG is special: the reference receiver emits
            // its initial state and notifications before the identifier
            // acknowledgement. Keep that order for clients that render the
            // first state while waiting for the exchange response.
            if (messageReply != null && messageType != 16) {
                writeVarint(replies, messageReply.length);
                replies.write(messageReply, 0, messageReply.length);
            }
            if (messageType == 16) {
                // CLIENT_UPDATES_CONFIG completes the normal MRP bootstrap.
                // pyatv's reference receiver pushes one current SET_STATE
                // snapshot before acknowledging this subscription.  This lets
                // Remote render a paused/playing surface immediately instead
                // of waiting for a later GET_STATE request.
                appendMessage(replies, stateResult(null));
                // Advertise the receiver's volume capabilities immediately so
                // Remote clients can enable their volume slider without waiting
                // for a later unsolicited update.
                if (volumeUpdatesEnabled) {
                    appendMessage(replies, volumeAvailabilityMessage());
                    appendMessage(replies, volumeCapabilitiesDidChangeMessage());
                    appendMessage(replies, volumeDidChangeNotification(listener.currentVolume()));
                }
                if (outputDeviceUpdatesEnabled) {
                    appendMessage(replies, outputDeviceUpdateMessage(listener.currentVolume()));
                }
                appendMessage(replies, deviceInfoUpdateMessage());
                if (messageReply != null) {
                    appendMessage(replies, messageReply);
                }
            }
            offset = nextOffset;
        }
        if (replies.size() == 0) {
            return null;
        }
        return wrapMessages(replies.toByteArray());
    }

    private static int protocolType(byte[] message) {
        ProtoReader reader = new ProtoReader(message);
        Field field = reader.next();
        return field != null && field.number == 1 && field.wireType == 0
                ? (int) field.varint : -1;
    }

    private byte[] parseProtocolMessage(byte[] message) {
        ProtoReader reader = new ProtoReader(message);
        int type = -1;
        String identifier = null;
        byte[] sendCommand = null;
        byte[] getVolume = null;
        byte[] setVolume = null;
        byte[] getVolumeMuted = null;
        byte[] setVolumeMuted = null;
        byte[] setState = null;
        byte[] setArtwork = null;
        byte[] clientUpdatesConfig = null;
        byte[] modifyOutputContext = null;
        byte[] removeOutputDevices = null;
        byte[] configureConnection = null;
        boolean playbackQueueRequest = false;
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return null;
            }
            if (field.number == 1 && field.wireType == 0) {
                type = (int) field.varint;
            } else if (field.number == 2 && field.wireType == 2) {
                identifier = new String(field.bytes, UTF8);
            } else if (field.number == 6 && field.wireType == 2) {
                sendCommand = field.bytes;
            } else if (field.number == 55 && field.wireType == 2) {
                setVolume = field.bytes;
            } else if (field.number == 53 && field.wireType == 2) {
                getVolume = field.bytes;
            } else if (field.number == 98 && field.wireType == 2) {
                getVolumeMuted = field.bytes;
            } else if (field.number == 100 && field.wireType == 2) {
                setVolumeMuted = field.bytes;
            } else if (field.number == 9 && field.wireType == 2) {
                setState = field.bytes;
            } else if (field.number == 10 && field.wireType == 2) {
                setArtwork = field.bytes;
            } else if (field.number == 37 && field.wireType == 2) {
                playbackQueueRequest = true;
            } else if (field.number == 21 && field.wireType == 2) {
                clientUpdatesConfig = field.bytes;
            } else if (field.number == 52 && field.wireType == 2) {
                // MODIFY_OUTPUT_CONTEXT_REQUEST_MESSAGE extension.
                modifyOutputContext = field.bytes;
            } else if (field.number == 70 && field.wireType == 2) {
                // REMOVE_OUTPUT_DEVICES_MESSAGE extension.
                removeOutputDevices = field.bytes;
            } else if (field.number == 94 && field.wireType == 2) {
                // CONFIGURE_CONNECTION_MESSAGE extension.
                configureConnection = field.bytes;
            }
        }
        if (type == 1 && sendCommand != null) {
            parseSendCommand(sendCommand);
            return sendCommandResult(identifier);
        } else if (type == 51 && setVolume != null) {
            parseSetVolume(setVolume);
            return volumeDidChangeResult(listener.currentVolume(), identifier);
        } else if (type == 49 && getVolume != null) {
            return volumeResult(listener.currentVolume(), identifier);
        } else if (type == 126 && getVolumeMuted != null) {
            return volumeMutedResult(listener.isMuted(), identifier);
        } else if (type == 128 && setVolumeMuted != null) {
            boolean muted = parseSetVolumeMuted(setVolumeMuted);
            listener.onMuteChanged(muted);
            return volumeMutedDidChangeResult(muted, identifier);
        } else if (type == 4 && setState != null) {
            parseSetState(setState);
        } else if (type == 3) {
            // GET_STATE is used by newer senders after the type-130 channel is
            // connected.  Returning the current SetStateMessage keeps the
            // sender's control surface synchronized with the receiver.
            return stateResult(identifier);
        } else if (type == 32 && playbackQueueRequest) {
            // A playback queue request is how newer Remote clients fetch
            // artwork and the current content item after the initial state.
            return stateResult(identifier);
        } else if (type == 15) {
            // DEVICE_INFO is the first MRP handshake message.  Newer Remote
            // clients use the nested capabilities to decide which follow-up
            // messages they can send, so return a real DeviceInfoMessage.
            ReceiverLog.i(TAG, "MediaRemote DEVICE_INFO received");
            return deviceInfoResult(identifier);
        } else if (type == 16) {
            // CLIENT_UPDATES_CONFIG is a request/response message.  We do not
            // need to subscribe to remote-player updates, but must acknowledge
            // the identifier when the sender supplies one.
            parseClientUpdatesConfig(clientUpdatesConfig);
            return emptyResult(identifier);
        } else if (type == 48 && modifyOutputContext != null) {
            handleModifyOutputContext(modifyOutputContext);
            // The reference MRP clients wait for the resulting output-device
            // notification instead of a separate business response.
            return null;
        } else if (type == 66 && removeOutputDevices != null) {
            handleRemoveOutputDevices(removeOutputDevices);
            return null;
        } else if (type == 120 && configureConnection != null) {
            // ConfigureConnectionMessage is sent without a length prefix by
            // some clients and is a fire-and-forget group assignment.
            handleConfigureConnection(configureConnection);
            return null;
        } else if (type == 24) {
            // Remote clients request a keyboard session during normal MRP
            // bootstrap. The launcher has no text input surface, but the
            // protocol still expects a KEYBOARD_MESSAGE response frame.
            return keyboardResult(identifier);
        } else if (type == 38) {
            // SET_CONNECTION_STATE is normally sent without a response.  A
            // few clients include an identifier and wait for an acknowledgement.
            return identifier == null ? null : emptyResult(identifier);
        } else if (type == 5 && setArtwork != null) {
            parseSetArtwork(setArtwork);
        } else if (type == 42) {
            // GENERIC_MESSAGE is the MRP heartbeat. The pyatv reference
            // receiver answers with an UNKNOWN_MESSAGE carrying the same
            // identifier; the heartbeat has no business payload to echo.
            return emptyResult(identifier);
        }
        return null;
    }

    /** Records the sender's MRP group assignment for diagnostics and reconnects. */
    private void handleConfigureConnection(byte[] data) {
        ProtoReader reader = new ProtoReader(data);
        String groupId = null;
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return;
            }
            if (field.number == 1 && field.wireType == 2) {
                groupId = new String(field.bytes, UTF8);
                break;
            }
        }
        mediaRemoteGroupId = groupId;
        ReceiverLog.i(TAG, "MediaRemote group configured: "
                + (groupId == null || groupId.length() == 0 ? "none" : groupId));
    }

    /** Applies the local endpoint portion of a speaker-group modification. */
    private void handleModifyOutputContext(byte[] data) {
        List<String> adding = new ArrayList<>();
        List<String> removing = new ArrayList<>();
        List<String> setting = new ArrayList<>();
        List<String> clusterAdding = new ArrayList<>();
        List<String> clusterRemoving = new ArrayList<>();
        List<String> clusterSetting = new ArrayList<>();
        ProtoReader reader = new ProtoReader(data);
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null || field.wireType != 2) {
                continue;
            }
            String value = new String(field.bytes, UTF8);
            if (field.number == 2) {
                adding.add(value);
            } else if (field.number == 3) {
                removing.add(value);
            } else if (field.number == 4) {
                setting.add(value);
            } else if (field.number == 5) {
                clusterAdding.add(value);
            } else if (field.number == 6) {
                clusterRemoving.add(value);
            } else if (field.number == 7) {
                clusterSetting.add(value);
            }
        }
        boolean changed = false;
        if (containsReceiver(adding) || containsReceiver(clusterAdding)) {
            outputDeviceSelected = true;
            changed = true;
        }
        if (containsReceiver(removing) || containsReceiver(clusterRemoving)) {
            outputDeviceSelected = false;
            changed = true;
        }
        if (!setting.isEmpty() || !clusterSetting.isEmpty()) {
            outputDeviceSelected = containsReceiver(setting) || containsReceiver(clusterSetting);
            changed = true;
        }
        if (changed) {
            ReceiverLog.i(TAG, "MediaRemote output context changed: selected="
                    + outputDeviceSelected);
            sendOutputDeviceUpdate();
        }
    }

    /** Applies a direct output-device removal request to this endpoint. */
    private void handleRemoveOutputDevices(byte[] data) {
        ProtoReader reader = new ProtoReader(data);
        boolean removed = false;
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null || field.wireType != 2 || field.number != 1) {
                continue;
            }
            if (receiverIdentifier.equals(new String(field.bytes, UTF8))) {
                removed = true;
                break;
            }
        }
        if (removed) {
            outputDeviceSelected = false;
            ReceiverLog.i(TAG, "MediaRemote removed local output device");
            sendOutputDeviceUpdate();
        }
    }

    private boolean containsReceiver(List<String> values) {
        for (String value : values) {
            if (receiverIdentifier.equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    private void parseClientUpdatesConfig(byte[] data) {
        if (data == null) {
            return;
        }
        ProtoReader reader = new ProtoReader(data);
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null || field.wireType != 0) {
                continue;
            }
            boolean enabled = field.varint != 0;
            if (field.number == 3) {
                volumeUpdatesEnabled = enabled;
            } else if (field.number == 5) {
                outputDeviceUpdatesEnabled = enabled;
            }
        }
    }

    private void parseSendCommand(byte[] data) {
        ProtoReader reader = new ProtoReader(data);
        int command = 0;
        Double position = null;
        Double skipInterval = null;
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return;
            }
            if (field.number == 1 && field.wireType == 0) {
                command = (int) field.varint;
            } else if (field.number == 2 && field.wireType == 2) {
                CommandOptions options = commandOptions(field.bytes);
                position = options.positionSeconds;
                skipInterval = options.skipIntervalSeconds;
            }
        }
        if (command != 0) {
            listener.onCommand(command, position, skipInterval, null);
        }
    }

    private CommandOptions commandOptions(byte[] options) {
        ProtoReader reader = new ProtoReader(options);
        Double position = null;
        Double skipInterval = null;
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return new CommandOptions(position, skipInterval);
            }
            if (field.number == 9 && field.wireType == 1) {
                position = Double.longBitsToDouble(field.fixed64);
            } else if (field.number == 5 && field.wireType == 5) {
                skipInterval = (double) Float.intBitsToFloat(field.fixed32);
            }
        }
        return new CommandOptions(position, skipInterval);
    }

    private void parseSetVolume(byte[] data) {
        ProtoReader reader = new ProtoReader(data);
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return;
            }
            if (field.number == 1 && field.wireType == 5) {
                listener.onCommand(0, null, null, Float.intBitsToFloat(field.fixed32));
                return;
            }
        }
    }

    private boolean parseSetVolumeMuted(byte[] data) {
        ProtoReader reader = new ProtoReader(data);
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return false;
            }
            if (field.number == 1 && field.wireType == 0) {
                return field.varint != 0;
            }
        }
        return false;
    }

    private void parseSetState(byte[] data) {
        ProtoReader reader = new ProtoReader(data);
        byte[] nowPlaying = null;
        PlaybackQueueState queueState = null;
        int playbackState = -1;
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return;
            }
            if (field.number == 1 && field.wireType == 2) {
                nowPlaying = field.bytes;
            } else if (field.number == 3 && field.wireType == 2) {
                queueState = parsePlaybackQueue(field.bytes);
            } else if (field.number == 6 && field.wireType == 0) {
                playbackState = (int) field.varint;
            }
        }
        NowPlayingInfo updated = queueState == null ? null : queueState.info;
        if (nowPlaying != null) {
            updated = parseNowPlayingInfo(nowPlaying);
        }
        if (updated == null) {
            updated = nowPlayingInfo;
        }
        byte[] artwork = queueState == null ? null : queueState.artwork;
        if (artwork != null && artwork.length > 0) {
            if (updated == null) {
                updated = new NowPlayingInfo(null, null, null, 0.0, 0.0,
                        1.0f, null, null);
            }
            updated = updated.withArtwork(queueState.artworkMimeType, artwork);
        }
        if (updated != null && updated != nowPlayingInfo) {
            nowPlayingInfo = updated;
            listener.onNowPlaying(updated);
        }
        // MRP's SetStateMessage schema defines Playing=1 and Paused=2. Newer
        // senders may use the broader MediaRemote values 3=stopped, 4=interrupted,
        // and 5=seeking; the latter two are safe pause states for this receiver.
        if (playbackState == 1) {
            this.playbackState = 1;
            listener.onCommand(1, null, null, null);
        } else if (playbackState == 2 || playbackState == 4 || playbackState == 5) {
            this.playbackState = 2;
            listener.onCommand(2, null, null, null);
        } else if (playbackState == 3) {
            this.playbackState = 3;
            listener.onCommand(4, null, null, null);
        }
    }

    private static final class PlaybackQueueState {
        final NowPlayingInfo info;
        final String artworkMimeType;
        final byte[] artwork;

        PlaybackQueueState(NowPlayingInfo info, String artworkMimeType, byte[] artwork) {
            this.info = info;
            this.artworkMimeType = artworkMimeType == null ? "image/jpeg" : artworkMimeType;
            this.artwork = artwork;
        }
    }

    /** Reads the first ContentItem and its metadata from PlaybackQueue. */
    private PlaybackQueueState parsePlaybackQueue(byte[] queue) {
        byte[] metadata = null;
        byte[] artwork = null;
        ProtoReader queueReader = new ProtoReader(queue);
        while (queueReader.hasNext()) {
            Field queueField = queueReader.next();
            if (queueField == null) {
                return null;
            }
            if (queueField.number != 2 || queueField.wireType != 2) {
                continue;
            }
            ProtoReader itemReader = new ProtoReader(queueField.bytes);
            while (itemReader.hasNext()) {
                Field itemField = itemReader.next();
                if (itemField == null) {
                    return new PlaybackQueueState(null, null, null);
                }
                if (itemField.number == 2 && itemField.wireType == 2) {
                    metadata = itemField.bytes;
                } else if (itemField.number == 3 && itemField.wireType == 2) {
                    artwork = itemField.bytes;
                }
            }
            break;
        }
        NowPlayingInfo info = parseContentItemMetadata(metadata);
        String mimeType = parseArtworkMimeType(metadata);
        return new PlaybackQueueState(info, mimeType, artwork);
    }

    /** Reads the standard ContentItemMetadata fields used by modern MRP senders. */
    private NowPlayingInfo parseContentItemMetadata(byte[] data) {
        if (data == null) {
            return null;
        }
        String title = null;
        String artist = null;
        String album = null;
        double duration = 0.0;
        double elapsed = 0.0;
        float rate = 0.0f;
        boolean found = false;
        ProtoReader reader = new ProtoReader(data);
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return null;
            }
            if (field.number == 1 && field.wireType == 2) {
                title = new String(field.bytes, UTF8);
                found = true;
            } else if (field.number == 6 && field.wireType == 2) {
                album = new String(field.bytes, UTF8);
                found = true;
            } else if (field.number == 7 && field.wireType == 2) {
                artist = new String(field.bytes, UTF8);
                found = true;
            } else if (field.number == 14 && field.wireType == 1) {
                duration = Double.longBitsToDouble(field.fixed64);
                found = true;
            } else if (field.number == 35 && field.wireType == 1) {
                elapsed = Double.longBitsToDouble(field.fixed64);
                found = true;
            } else if (field.number == 39 && field.wireType == 5) {
                rate = Float.intBitsToFloat(field.fixed32);
                found = true;
            }
        }
        return found ? new NowPlayingInfo(title, artist, album, Math.max(0.0, duration),
                Math.max(0.0, elapsed), rate,
                nowPlayingInfo == null ? null : nowPlayingInfo.artworkMimeType,
                nowPlayingInfo == null ? null : nowPlayingInfo.artwork) : null;
    }

    private String parseArtworkMimeType(byte[] metadata) {
        if (metadata == null) {
            return null;
        }
        ProtoReader reader = new ProtoReader(metadata);
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return null;
            }
            if (field.number == 31 && field.wireType == 2) {
                return new String(field.bytes, UTF8);
            }
        }
        return null;
    }

    private void parseSetArtwork(byte[] data) {
        ProtoReader reader = new ProtoReader(data);
        byte[] artwork = null;
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return;
            }
            if (field.number == 1 && field.wireType == 2) {
                artwork = field.bytes;
                break;
            }
        }
        if (artwork == null || artwork.length == 0) {
            return;
        }
        if (nowPlayingInfo == null) {
            nowPlayingInfo = new NowPlayingInfo(null, null, null, 0.0, 0.0,
                    1.0f, null, null);
        }
        nowPlayingInfo = nowPlayingInfo.withArtwork("image/jpeg", artwork);
        listener.onNowPlaying(nowPlayingInfo);
    }

    private NowPlayingInfo parseNowPlayingInfo(byte[] data) {
        String title = nowPlayingInfo == null ? null : nowPlayingInfo.title;
        String artist = nowPlayingInfo == null ? null : nowPlayingInfo.artist;
        String album = nowPlayingInfo == null ? null : nowPlayingInfo.album;
        double duration = nowPlayingInfo == null ? 0.0 : nowPlayingInfo.durationSeconds;
        double elapsed = nowPlayingInfo == null ? 0.0 : nowPlayingInfo.elapsedSeconds;
        float rate = nowPlayingInfo == null ? 1.0f : nowPlayingInfo.playbackRate;
        boolean found = false;
        ProtoReader reader = new ProtoReader(data);
        while (reader.hasNext()) {
            Field field = reader.next();
            if (field == null) {
                return null;
            }
            if (field.number == 1 && field.wireType == 2) {
                album = new String(field.bytes, UTF8);
                found = true;
            } else if (field.number == 2 && field.wireType == 2) {
                artist = new String(field.bytes, UTF8);
                found = true;
            } else if (field.number == 3 && field.wireType == 1) {
                duration = Double.longBitsToDouble(field.fixed64);
                found = true;
            } else if (field.number == 4 && field.wireType == 1) {
                elapsed = Double.longBitsToDouble(field.fixed64);
                found = true;
            } else if (field.number == 5 && field.wireType == 5) {
                rate = Float.intBitsToFloat(field.fixed32);
                found = true;
            } else if (field.number == 9 && field.wireType == 2) {
                title = new String(field.bytes, UTF8);
                found = true;
            }
        }
        return found ? new NowPlayingInfo(title, artist, album, Math.max(0.0, duration),
                Math.max(0.0, elapsed), rate, nowPlayingInfo == null ? null : nowPlayingInfo.artworkMimeType,
                nowPlayingInfo == null ? null : nowPlayingInfo.artwork) : null;
    }

    private byte[] sendCommandResult(String identifier) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeVarintField(body, 1, 0); // SendError.NoError
        writeVarintField(body, 2, 0); // HandlerReturnStatus.Success
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 2); // SEND_COMMAND_RESULT_MESSAGE
        writeBytesField(result, 7, body.toByteArray());
        addIdentifier(result, identifier);
        return result.toByteArray();
    }

    /** Minimal successful response used for identifier-bearing handshake requests. */
    private byte[] emptyResult(String identifier) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 0); // UNKNOWN_MESSAGE / empty acknowledgement
        addIdentifier(result, identifier);
        writeStringField(result, 85, UUID.randomUUID().toString().toUpperCase());
        return result.toByteArray();
    }

    /** Returns the minimal keyboard session response used during MRP startup. */
    private byte[] keyboardResult(String identifier) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 23); // KEYBOARD_MESSAGE
        addIdentifier(result, identifier);
        writeStringField(result, 85, receiverIdentifier);
        return result.toByteArray();
    }

    /** Encodes the receiver capabilities carried by DEVICE_INFO_MESSAGE. */
    private byte[] deviceInfoResult(String identifier) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 15); // DEVICE_INFO_MESSAGE
        addIdentifier(result, identifier);
        writeStringField(result, 85, receiverIdentifier);

        ByteArrayOutputStream info = new ByteArrayOutputStream();
        writeStringField(info, 1, receiverIdentifier);
        writeStringField(info, 2, receiverName);
        writeStringField(info, 3, "Apple TV");
        writeStringField(info, 4, "Android TV API 19");
        writeStringField(info, 5, "com.apple.mediaremoted");
        writeStringField(info, 6, ReceiverConfiguration.SOURCE_VERSION);
        writeVarintField(info, 7, 1); // protocolVersion
        writeVarintField(info, 8, 108); // lastSupportedMessageType
        writeVarintField(info, 9, 1); // supportsSystemPairing
        writeVarintField(info, 10, 1); // allowsPairing
        writeVarintField(info, 11, 1); // connected
        writeStringField(info, 12, "com.apple.TVMusic");
        writeVarintField(info, 13, 1); // supportsACL
        writeVarintField(info, 14, 1); // supportsSharedQueue
        writeVarintField(info, 15, 1); // supportsExtendedMotion
        writeVarintField(info, 17, 2); // sharedQueueVersion
        writeStringField(info, 19, receiverIdentifier); // deviceUID
        writeVarintField(info, 21, 4); // DeviceClass.AppleTV
        writeVarintField(info, 22, 1); // logicalDeviceCount
        writeBytesField(result, 20, info.toByteArray()); // DeviceInfoMessage extension
        return result.toByteArray();
    }

    /** Sends the same descriptor as DEVICE_INFO_UPDATE_MESSAGE after bootstrap. */
    private byte[] deviceInfoUpdateMessage() {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 37); // DEVICE_INFO_UPDATE_MESSAGE
        writeStringField(result, 85, receiverIdentifier);
        ByteArrayOutputStream info = new ByteArrayOutputStream();
        writeStringField(info, 1, receiverIdentifier);
        writeStringField(info, 2, receiverName);
        writeStringField(info, 3, "Apple TV");
        writeStringField(info, 4, "Android TV API 19");
        writeStringField(info, 5, "com.apple.mediaremoted");
        writeStringField(info, 6, ReceiverConfiguration.SOURCE_VERSION);
        writeVarintField(info, 7, 1);
        writeVarintField(info, 8, 108);
        writeVarintField(info, 9, 1);
        writeVarintField(info, 10, 1);
        writeVarintField(info, 11, 1);
        writeStringField(info, 12, "com.apple.TVMusic");
        writeVarintField(info, 13, 1);
        writeVarintField(info, 14, 1);
        writeVarintField(info, 15, 1);
        writeVarintField(info, 17, 2);
        writeStringField(info, 19, receiverIdentifier);
        writeVarintField(info, 21, 4);
        writeVarintField(info, 22, 1);
        writeBytesField(result, 20, info.toByteArray());
        return result.toByteArray();
    }

    /** Encodes the current state as a MRP SET_STATE_MESSAGE response. */
    private byte[] stateResult(String identifier) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 4); // SET_STATE_MESSAGE
        ByteArrayOutputStream state = new ByteArrayOutputStream();
        if (nowPlayingInfo != null) {
            ByteArrayOutputStream info = new ByteArrayOutputStream();
            if (nowPlayingInfo.album != null) writeStringField(info, 1, nowPlayingInfo.album);
            if (nowPlayingInfo.artist != null) writeStringField(info, 2, nowPlayingInfo.artist);
            if (nowPlayingInfo.durationSeconds > 0.0) {
                writeDoubleField(info, 3, nowPlayingInfo.durationSeconds);
            }
            writeDoubleField(info, 4, Math.max(0.0, nowPlayingInfo.elapsedSeconds));
            writeFixed32Field(info, 5, Float.floatToIntBits(nowPlayingInfo.playbackRate));
            writeDoubleField(info, 8, appleTimeNow());
            if (nowPlayingInfo.title != null) writeStringField(info, 9, nowPlayingInfo.title);
            writeBytesField(state, 1, info.toByteArray()); // nowPlayingInfo
            ByteArrayOutputStream item = new ByteArrayOutputStream();
            writeStringField(item, 1, receiverIdentifier);
            ByteArrayOutputStream metadata = new ByteArrayOutputStream();
            if (nowPlayingInfo.title != null) writeStringField(metadata, 1, nowPlayingInfo.title);
            if (nowPlayingInfo.artist != null) writeStringField(metadata, 7, nowPlayingInfo.artist);
            if (nowPlayingInfo.album != null) writeStringField(metadata, 6, nowPlayingInfo.album);
            if (nowPlayingInfo.durationSeconds > 0.0) {
                writeDoubleField(metadata, 14, nowPlayingInfo.durationSeconds);
            }
            writeDoubleField(metadata, 35, Math.max(0.0, nowPlayingInfo.elapsedSeconds));
            writeFixed32Field(metadata, 39, Float.floatToIntBits(nowPlayingInfo.playbackRate));
            writeVarintField(metadata, 4, 1); // isPlayable
            writeVarintField(metadata, 27, nowPlayingInfo.playbackRate > 0.0f ? 1 : 0);
            writeVarintField(metadata, 64, 1); // mediaType.audio
            writeVarintField(metadata, 65, 1); // mediaSubType.music
            writeDoubleField(metadata, 74, appleTimeNow()); // elapsedTimeTimestamp
            if (nowPlayingInfo.artwork != null && nowPlayingInfo.artwork.length > 0) {
                writeVarintField(metadata, 19, 1); // artworkAvailable
                if (nowPlayingInfo.artworkMimeType != null) {
                    writeStringField(metadata, 31, nowPlayingInfo.artworkMimeType);
                }
                writeBytesField(item, 3, nowPlayingInfo.artwork);
            }
            if (metadata.size() > 0) {
                writeBytesField(item, 2, metadata.toByteArray()); // ContentItemMetadata
            }
            if (item.size() > 0) {
                ByteArrayOutputStream queue = new ByteArrayOutputStream();
                writeVarintField(queue, 1, 0); // location
                writeBytesField(queue, 2, item.toByteArray()); // contentItems[0]
                writeBytesField(state, 3, queue.toByteArray()); // playbackQueue
            }
        }
        int stateValue = playbackState;
        if (nowPlayingInfo != null && stateValue != 3) {
            stateValue = nowPlayingInfo.playbackRate > 0.0f ? 1 : 2;
        }
        writeVarintField(state, 6, stateValue);
        writeDoubleField(state, 11, appleTimeNow());
        writeSupportedCommands(state);
        writeStringField(state, 5, "MTGA LauncherTV");
        writeBytesField(result, 9, state.toByteArray()); // SetStateMessage extension
        addIdentifier(result, identifier);
        writeStringField(result, 85, UUID.randomUUID().toString().toUpperCase());
        return result.toByteArray();
    }

    private static void addIdentifier(ByteArrayOutputStream out, String identifier) {
        if (identifier != null && identifier.length() > 0) {
            writeStringField(out, 2, identifier);
        }
    }

    /** SupportedCommands { repeated CommandInfo supportedCommands = 1; }. */
    private static void writeSupportedCommands(ByteArrayOutputStream state) {
        int[] commands = new int[] {1, 2, 3, 4, 5, 6, 13, 14, 15, 16, 18, 19, 45};
        ByteArrayOutputStream supported = new ByteArrayOutputStream();
        for (int command : commands) {
            ByteArrayOutputStream commandInfo = new ByteArrayOutputStream();
            writeVarintField(commandInfo, 1, command);
            writeVarintField(commandInfo, 2, 1);
            writeBytesField(supported, 1, commandInfo.toByteArray());
        }
        writeBytesField(state, 2, supported.toByteArray());
    }

    private static double appleTimeNow() {
        return System.currentTimeMillis() / 1000.0 - 978307200.0;
    }

    private byte[] volumeResult(float currentVolume, String identifier) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 50); // GET_VOLUME_RESULT_MESSAGE
        ByteArrayOutputStream volume = new ByteArrayOutputStream();
        float normalized = Math.max(0.0f, Math.min(1.0f, currentVolume));
        writeFixed32Field(volume, 1, Float.floatToIntBits(normalized));
        writeBytesField(result, 54, volume.toByteArray());
        addIdentifier(result, identifier);
        return result.toByteArray();
    }

    private byte[] volumeDidChangeResult(float currentVolume, String identifier) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 52); // VOLUME_DID_CHANGE_MESSAGE
        ByteArrayOutputStream volume = new ByteArrayOutputStream();
        float normalized = Math.max(0.0f, Math.min(1.0f, currentVolume));
        writeFixed32Field(volume, 1, Float.floatToIntBits(normalized));
        writeBytesField(result, 56, volume.toByteArray());
        addIdentifier(result, identifier);
        return result.toByteArray();
    }

    private byte[] volumeMutedResult(boolean muted, String identifier) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 127); // GET_VOLUME_MUTED_RESULT_MESSAGE
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeVarintField(body, 1, muted ? 1 : 0);
        writeBytesField(result, 99, body.toByteArray());
        addIdentifier(result, identifier);
        return result.toByteArray();
    }

    private byte[] volumeMutedDidChangeResult(boolean muted, String identifier) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 129); // VOLUME_MUTED_DID_CHANGE_MESSAGE
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeVarintField(body, 1, muted ? 1 : 0);
        writeStringField(body, 2, receiverIdentifier); // outputDeviceUID
        writeBytesField(result, 101, body.toByteArray());
        addIdentifier(result, identifier);
        return result.toByteArray();
    }

    /** Unsolicited MRP notification describing the receiver volume controls. */
    private byte[] volumeAvailabilityMessage() {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 17); // VOLUME_CONTROL_AVAILABILITY_MESSAGE
        ByteArrayOutputStream availability = new ByteArrayOutputStream();
        writeVarintField(availability, 1, 1); // volumeControlAvailable
        writeVarintField(availability, 2, 3); // VolumeCapabilities.Both
        writeBytesField(result, 22, availability.toByteArray());
        writeStringField(result, 85, receiverIdentifier);
        return result.toByteArray();
    }

    /** Unsolicited current volume update paired with volumeAvailabilityMessage. */
    private byte[] volumeDidChangeNotification(float currentVolume) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 52); // VOLUME_DID_CHANGE_MESSAGE
        ByteArrayOutputStream volume = new ByteArrayOutputStream();
        float normalized = Math.max(0.0f, Math.min(1.0f, currentVolume));
        writeFixed32Field(volume, 1, Float.floatToIntBits(normalized));
        writeStringField(volume, 3, receiverIdentifier); // outputDeviceUID
        writeBytesField(result, 56, volume.toByteArray());
        writeStringField(result, 85, receiverIdentifier);
        return result.toByteArray();
    }

    /** Sends the endpoint-scoped capability update used by current Remote clients. */
    private byte[] volumeCapabilitiesDidChangeMessage() {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 64); // VOLUME_CONTROL_CAPABILITIES_DID_CHANGE_MESSAGE
        ByteArrayOutputStream capabilities = new ByteArrayOutputStream();
        writeVarintField(capabilities, 1, 1); // volumeControlAvailable
        writeVarintField(capabilities, 2, 3); // VolumeCapabilities.Both
        ByteArrayOutputStream change = new ByteArrayOutputStream();
        writeBytesField(change, 1, capabilities.toByteArray()); // capabilities
        writeStringField(change, 4, receiverIdentifier); // outputDeviceUID
        writeBytesField(result, 68, change.toByteArray());
        writeStringField(result, 85, receiverIdentifier);
        return result.toByteArray();
    }

    /** MRP output device descriptor used by Remote's route and volume UI. */
    private byte[] outputDeviceUpdateMessage(float currentVolume) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeVarintField(result, 1, 65); // UPDATE_OUTPUT_DEVICE_MESSAGE
        ByteArrayOutputStream descriptor = new ByteArrayOutputStream();
        writeStringField(descriptor, 1, receiverName);
        writeStringField(descriptor, 2, receiverIdentifier);
        writeStringField(descriptor, 4, "MTGA-Legacy");
        String groupId = mediaRemoteGroupId;
        if (groupId != null && groupId.length() > 0) {
            writeStringField(descriptor, 3, groupId); // groupID
            writeStringField(descriptor, 51, groupId); // airPlayGroupID
        }
        writeVarintField(descriptor, 7, 1); // isRemoteControllable
        writeVarintField(descriptor, 9, 0); // isGroupable
        writeVarintField(descriptor, 10, 1); // DeviceType.AirPlay
        writeVarintField(descriptor, 11, 11); // DeviceSubType.TV
        writeVarintField(descriptor, 14, 0); // isLocalDevice
        writeVarintField(descriptor, 15, 1); // supportsExternalScreen
        writeFixed32Field(descriptor, 24, Float.floatToIntBits(
                Math.max(0.0f, Math.min(1.0f, currentVolume))));
        writeVarintField(descriptor, 68, listener.isMuted() ? 1 : 0); // volumeMuted
        writeVarintField(descriptor, 25, outputDeviceSelected ? 1 : 0);
        writeVarintField(descriptor, 29, 1); // supportsBufferedAirPlay
        writeVarintField(descriptor, 33, outputDeviceSelected ? 1 : 0);
        writeVarintField(descriptor, 37, 3); // volumeCapabilities.Both
        writeVarintField(descriptor, 39, 1); // supportsHAP
        writeVarintField(descriptor, 59, 1); // isClusterLeader
        ByteArrayOutputStream update = new ByteArrayOutputStream();
        writeBytesField(update, 1, descriptor.toByteArray()); // outputDevices[0]
        writeStringField(update, 2, receiverIdentifier); // endpointUID
        writeBytesField(result, 69, update.toByteArray());
        writeStringField(result, 85, receiverIdentifier);
        return result.toByteArray();
    }

    /** Sends a runtime MRP volume update on the encrypted DataStream channel. */
    void notifyVolumeChanged(float currentVolume) {
        if (volumeUpdatesEnabled) {
            sendUnsolicited(volumeDidChangeNotification(currentVolume));
        }
        if (outputDeviceUpdatesEnabled) {
            sendUnsolicited(outputDeviceUpdateMessage(currentVolume));
        }
    }

    /** Sends a runtime MRP mute update on the encrypted DataStream channel. */
    void notifyMuteChanged(boolean muted) {
        if (volumeUpdatesEnabled) {
            sendUnsolicited(volumeMutedDidChangeResult(muted, null));
        }
        if (outputDeviceUpdatesEnabled) {
            sendUnsolicited(outputDeviceUpdateMessage(listener.currentVolume()));
        }
    }

    /** Re-announces the current output route after an MRP topology request. */
    private void sendOutputDeviceUpdate() {
        if (outputDeviceUpdatesEnabled) {
            sendUnsolicited(outputDeviceUpdateMessage(listener.currentVolume()));
        }
    }

    /** Sends an MRP notification using the same sync/comm frame as pyatv. */
    private void sendUnsolicited(byte[] message) {
        HapFrameOutputStream output = outputStream;
        if (!running || output == null || message == null) {
            return;
        }
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        appendMessage(payload, message);
        byte[] framePayload = wrapMessages(payload.toByteArray());
        synchronized (outputLock) {
            try {
                writeDataMessage(output, framePayload);
            } catch (IOException error) {
                ReceiverLog.d(TAG, "MediaRemote notification failed: " + error);
            }
        }
    }

    private void writeDataMessage(HapFrameOutputStream output, byte[] framePayload) throws IOException {
        byte[] header = new byte[HEADER_LENGTH];
        writeInt(header, 0, HEADER_LENGTH + framePayload.length);
        System.arraycopy("sync".getBytes(ASCII), 0, header, 4, 4);
        System.arraycopy("comm".getBytes(ASCII), 0, header, 16, 4);
        writeLong(header, 20, outboundSequence.getAndIncrement());
        output.write(header);
        output.write(framePayload);
        output.flush();
    }

    private static void appendMessage(ByteArrayOutputStream out, byte[] message) {
        writeVarint(out, message.length);
        out.write(message, 0, message.length);
    }

    private byte[] wrapMessage(byte[] message) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        writeVarint(data, message.length);
        data.write(message, 0, message.length);
        return wrapMessages(data.toByteArray());
    }

    private byte[] wrapMessages(byte[] dataBytes) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("data", dataBytes);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("params", params);
        return BinaryPropertyList.write(envelope);
    }

    private void writeReply(HapFrameOutputStream output, byte[] request) throws IOException {
        int size = HEADER_LENGTH;
        byte[] reply = new byte[HEADER_LENGTH];
        writeInt(reply, 0, size);
        System.arraycopy("rply".getBytes(ASCII), 0, reply, 4, 4);
        System.arraycopy(request, 20, reply, 20, 8);
        output.write(reply);
        output.flush();
    }

    private static void writeVarintField(ByteArrayOutputStream out, int field, long value) {
        writeVarint(out, ((long) field << 3));
        writeVarint(out, value);
    }

    private static void writeBytesField(ByteArrayOutputStream out, int field, byte[] value) {
        writeVarint(out, ((long) field << 3) | 2L);
        writeVarint(out, value.length);
        out.write(value, 0, value.length);
    }

    private static void writeStringField(ByteArrayOutputStream out, int field, String value) {
        byte[] bytes = value.getBytes(UTF8);
        writeBytesField(out, field, bytes);
    }

    private static void writeDoubleField(ByteArrayOutputStream out, int field, double value) {
        writeVarint(out, ((long) field << 3) | 1L);
        long bits = Double.doubleToLongBits(value);
        for (int i = 0; i < 8; i++) {
            out.write((int) (bits >>> (i * 8)) & 0xff);
        }
    }

    private static void writeFixed32Field(ByteArrayOutputStream out, int field, int value) {
        writeVarint(out, ((long) field << 3) | 5L);
        out.write(value & 0xff);
        out.write((value >>> 8) & 0xff);
        out.write((value >>> 16) & 0xff);
        out.write((value >>> 24) & 0xff);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        do {
            int current = (int) (value & 0x7f);
            value >>>= 7;
            if (value != 0) {
                current |= 0x80;
            }
            out.write(current);
        } while (value != 0);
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
        throw new EOFException("MediaRemote frame ended inside header");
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

    private static void writeLong(byte[] data, int offset, long value) {
        for (int index = 7; index >= 0; index--) {
            data[offset + index] = (byte) value;
            value >>>= 8;
        }
    }

    private static Varint readVarint(byte[] data, int offset) {
        long value = 0;
        for (int i = 0; i < 10 && offset + i < data.length; i++) {
            int current = data[offset + i] & 0xff;
            value |= (long) (current & 0x7f) << (i * 7);
            if ((current & 0x80) == 0) {
                return new Varint(value, offset + i + 1);
            }
        }
        return null;
    }

    private static final class Varint {
        final long value;
        final int nextOffset;

        Varint(long value, int nextOffset) {
            this.value = value;
            this.nextOffset = nextOffset;
        }
    }

    private static final class CommandOptions {
        final Double positionSeconds;
        final Double skipIntervalSeconds;

        CommandOptions(Double positionSeconds, Double skipIntervalSeconds) {
            this.positionSeconds = positionSeconds;
            this.skipIntervalSeconds = skipIntervalSeconds;
        }
    }

    private static final class Field {
        final int number;
        final int wireType;
        final long varint;
        final long fixed64;
        final int fixed32;
        final byte[] bytes;

        Field(int number, int wireType, long varint, long fixed64, int fixed32, byte[] bytes) {
            this.number = number;
            this.wireType = wireType;
            this.varint = varint;
            this.fixed64 = fixed64;
            this.fixed32 = fixed32;
            this.bytes = bytes;
        }
    }

    private static final class ProtoReader {
        private final byte[] data;
        private int offset;

        ProtoReader(byte[] data) {
            this.data = data;
        }

        boolean hasNext() {
            return offset < data.length;
        }

        Field next() {
            Varint key = readVarint(data, offset);
            if (key == null || key.value > Integer.MAX_VALUE) {
                return null;
            }
            offset = key.nextOffset;
            int number = (int) (key.value >>> 3);
            int wireType = (int) (key.value & 7);
            if (number <= 0) {
                return null;
            }
            if (wireType == 0) {
                Varint value = readVarint(data, offset);
                if (value == null) return null;
                offset = value.nextOffset;
                return new Field(number, wireType, value.value, 0, 0, null);
            }
            if (wireType == 1) {
                if (offset + 8 > data.length) return null;
                long value = ByteBuffer.wrap(data, offset, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
                offset += 8;
                return new Field(number, wireType, 0, value, 0, null);
            }
            if (wireType == 2) {
                Varint length = readVarint(data, offset);
                if (length == null || length.value < 0 || length.value > MAXIMUM_PROTOBUF
                        || length.value > data.length - length.nextOffset) return null;
                offset = length.nextOffset;
                byte[] value = new byte[(int) length.value];
                System.arraycopy(data, offset, value, 0, value.length);
                offset += value.length;
                return new Field(number, wireType, 0, 0, 0, value);
            }
            if (wireType == 5) {
                if (offset + 4 > data.length) return null;
                int value = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                offset += 4;
                return new Field(number, wireType, 0, 0, value, null);
            }
            return null;
        }
    }
}
