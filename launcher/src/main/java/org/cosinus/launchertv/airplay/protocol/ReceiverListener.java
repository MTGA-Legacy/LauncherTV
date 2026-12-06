package org.cosinus.launchertv.airplay.protocol;

import java.util.Map;

/** Callbacks from the protocol layer to the media and user interface layer. Called on network threads. */
public interface ReceiverListener {

    /** Displays or clears the legacy AirPlay PIN shown while a sender pairs. */
    default void onPairingPin(String pin) {
    }

    /** A client completed its first SETUP. */
    void onClientConnected(String clientName, String clientModel);

    /** The client that owned the receiver disconnected or tore everything down. */
    void onClientDisconnected();

    void onMirroringStarted();

    void onMirroringStopped();

    /** New H.264 parameter sets, sent at start and whenever the picture size changes. */
    void onVideoParameters(byte[] sequenceParameterSet, byte[] pictureParameterSet, int width, int height);

    /** One access unit in Annex B format (start codes). The array is owned by the callee. */
    void onVideoFrame(byte[] accessUnit, long timestampNanoseconds, boolean keyFrame);

    /**
     * An audio stream started.
     *
     * @param compressionType AirPlay "ct": 1 PCM, 2 ALAC, 3/4 AAC-LC, 8 AAC-ELD
     * @param samplesPerFrame AirPlay "spf"
     * @param sampleRate      AirPlay "sr", in samples per second
     * @param screenAudio     true when the audio accompanies screen mirroring
     */
    void onAudioStarted(int compressionType, int samplesPerFrame, int sampleRate, boolean screenAudio);

    /** One decrypted audio frame, in sequence order. The array is owned by the callee. */
    void onAudioFrame(byte[] frame, long rtpTimestamp);

    void onAudioFlush();

    void onAudioStopped();

    /** Changes native AirPlay audio playback rate; rate 0 pauses and rate 1 resumes. */
    void onAudioRate(float rate);

    /** Starts or pauses native audio against RTP and local monotonic clock anchors. */
    void onAudioRateAnchor(float rate, long rtpTimestamp, long localMonotonicNanos);

    /** Updates an active audio stream's RTP-to-local-time sync without flushing buffered frames. */
    void onAudioSyncAnchor(long rtpTimestamp, long localMonotonicNanos);

    /**
     * Seeks a native AirPlay audio timeline. The sender supplies the new RTP/time anchor
     * immediately after this command; the renderer must discard frames from the old timeline.
     */
    void onAudioSeek(double positionSeconds);

    /** Volume in AirPlay decibels: 0 is full scale, -30 the quietest audible step, -144 mute. */
    void onVolume(float decibels);

    /** Now-playing title, progress and optional artwork from the sender. */
    void onNowPlaying(NowPlayingInfo info);

    /** A still image (JPEG) sent with the AirPlay photo protocol. */
    void onPhoto(byte[] image);

    void onPhotoStopped();

    /** A URL based AirPlay video request (POST /play). */
    void onVideoUrl(String url, double startPosition, boolean relativePosition,
                    Map<String, String> headers);

    /** Stops URL based AirPlay video playback (POST /stop). */
    void onVideoUrlStopped();

    /** Changes URL playback rate; rate 0 is pause and rate 1 is normal playback. */
    void onVideoUrlRate(float rate);

    /** Seeks URL playback to an absolute position in seconds. */
    void onVideoUrlScrub(double positionSeconds);
}
