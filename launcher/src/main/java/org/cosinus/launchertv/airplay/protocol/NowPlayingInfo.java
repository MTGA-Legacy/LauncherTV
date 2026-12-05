package org.cosinus.launchertv.airplay.protocol;

/**
 * Now playing data carried by AirPlay 1 DMAP or AirPlay 2 MediaRemote events.
 * Artwork is kept as the original encoded bytes so API 19 can decode it only when the UI needs it.
 */
public final class NowPlayingInfo {
    public final String title;
    public final String artist;
    public final String album;
    public final double durationSeconds;
    public final double elapsedSeconds;
    public final float playbackRate;
    public final String artworkMimeType;
    public final byte[] artwork;

    public NowPlayingInfo(String title, String artist, String album, double durationSeconds,
            double elapsedSeconds, float playbackRate, String artworkMimeType, byte[] artwork) {
        this.title = title;
        this.artist = artist;
        this.album = album;
        this.durationSeconds = durationSeconds;
        this.elapsedSeconds = elapsedSeconds;
        this.playbackRate = playbackRate;
        this.artworkMimeType = artworkMimeType;
        this.artwork = artwork == null ? null : artwork.clone();
    }

    public NowPlayingInfo withArtwork(String mimeType, byte[] data) {
        return new NowPlayingInfo(title, artist, album, durationSeconds, elapsedSeconds,
                playbackRate, mimeType, data);
    }

    public NowPlayingInfo withPlayback(double duration, double elapsed, float rate) {
        return new NowPlayingInfo(title, artist, album, duration, elapsed, rate,
                artworkMimeType, artwork);
    }

    public String displayTitle() {
        if (title != null && title.length() > 0 && artist != null && artist.length() > 0) {
            return title + " — " + artist;
        }
        if (title != null && title.length() > 0) {
            return title;
        }
        if (artist != null && artist.length() > 0) {
            return artist;
        }
        return "AirPlay audio";
    }
}
