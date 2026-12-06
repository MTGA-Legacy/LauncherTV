package org.cosinus.launchertv.airplay.protocol;

import java.nio.charset.Charset;
import java.util.Map;

/** Parsers for the two public AirPlay now-playing metadata formats. */
public final class AirPlayMetadata {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset ASCII = Charset.forName("US-ASCII");

    private AirPlayMetadata() {
    }

    /** Parses the DMAP tagged body used by AirPlay 1 SET_PARAMETER. */
    public static NowPlayingInfo parseDmap(byte[] data) {
        String title = null;
        String artist = null;
        String album = null;
        double duration = 0.0;
        double elapsed = 0.0;
        float rate = 1.0f;
        byte[] artwork = null;
        String artworkMime = null;
        int offset = 0;
        while (data != null && offset + 8 <= data.length) {
            String tag = new String(data, offset, 4, ASCII);
            int length = ((data[offset + 4] & 0xFF) << 24) | ((data[offset + 5] & 0xFF) << 16)
                    | ((data[offset + 6] & 0xFF) << 8) | (data[offset + 7] & 0xFF);
            offset += 8;
            if (length < 0 || length > data.length - offset) {
                break;
            }
            if ("minm".equals(tag)) {
                title = text(data, offset, length);
            } else if ("asar".equals(tag)) {
                artist = text(data, offset, length);
            } else if ("asal".equals(tag)) {
                album = text(data, offset, length);
            } else if ("astm".equals(tag)) {
                duration = integer(data, offset, length) / 1000.0;
            } else if ("assr".equals(tag)) {
                rate = (float) integer(data, offset, length) / 1000.0f;
                if (rate == 0.0f) {
                    rate = 1.0f;
                }
            } else if ("PICT".equals(tag) || "paas".equals(tag)) {
                artwork = new byte[length];
                System.arraycopy(data, offset, artwork, 0, length);
                artworkMime = "image/jpeg";
            }
            offset += length;
        }
        return new NowPlayingInfo(title, artist, album, duration, elapsed, rate, artworkMime, artwork);
    }

    /** Parses AirPlay 1 text/parameters progress expressed as RTP timestamps. */
    public static NowPlayingInfo parseTextParameters(String text, NowPlayingInfo previous) {
        if (text == null) {
            return previous;
        }
        String progress = null;
        String rateValue = null;
        for (String line : text.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if ("progress".equalsIgnoreCase(name)) {
                progress = value;
            } else if ("rate".equalsIgnoreCase(name)) {
                rateValue = value;
            }
        }
        if (progress == null) {
            return previous;
        }
        String[] values = progress.split("/");
        if (values.length < 3) {
            return previous;
        }
        try {
            long start = Long.parseLong(values[0].trim()) & 0xFFFFFFFFL;
            long current = Long.parseLong(values[1].trim()) & 0xFFFFFFFFL;
            long end = Long.parseLong(values[2].trim()) & 0xFFFFFFFFL;
            double elapsed = ((current - start) & 0xFFFFFFFFL) / 44100.0;
            double computedDuration = ((end - start) & 0xFFFFFFFFL) / 44100.0;
            double duration = previous == null || previous.durationSeconds <= 0.0
                    ? computedDuration : previous.durationSeconds;
            float rate = previous == null ? 1.0f : previous.playbackRate;
            if (rateValue != null) {
                rate = Float.parseFloat(rateValue);
            }
            if (previous == null) {
                return new NowPlayingInfo(null, null, null, duration, elapsed, rate, null, null);
            }
            return previous.withPlayback(duration, elapsed, rate);
        } catch (NumberFormatException error) {
            return previous;
        }
    }

    /** Parses AirPlay 2 updateMRNowPlayingInfo / updateMRPlaybackState plist values. */
    public static NowPlayingInfo parseMediaRemote(Map<String, Object> command,
            NowPlayingInfo previous) {
        if (command == null) {
            return previous;
        }
        Object params = command.get("params");
        if (!(params instanceof Map)) {
            return previous;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> outer = (Map<String, Object>) params;
        Object nested = outer.get("params");
        @SuppressWarnings("unchecked")
        Map<String, Object> values = nested instanceof Map ? (Map<String, Object>) nested : outer;
        String title = string(first(values, "Title", "kMRMediaRemoteNowPlayingInfoTitle"),
                previous == null ? null : previous.title);
        String artist = string(first(values, "Artist", "kMRMediaRemoteNowPlayingInfoArtist"),
                previous == null ? null : previous.artist);
        String album = string(first(values, "Album", "kMRMediaRemoteNowPlayingInfoAlbum"),
                previous == null ? null : previous.album);
        double duration = number(first(values, "Duration", "duration", "kMRMediaRemoteNowPlayingInfoDuration"),
                previous == null ? 0.0 : previous.durationSeconds);
        double elapsed = number(first(values, "ElapsedTime", "elapsedTime", "kMRMediaRemoteNowPlayingInfoElapsedTime"),
                previous == null ? 0.0 : previous.elapsedSeconds);
        float rate = (float) number(first(values, "PlaybackRate", "playbackRate",
                "kMRMediaRemoteNowPlayingInfoPlaybackRate"),
                previous == null ? 1.0 : previous.playbackRate);
        Object playbackState = first(values, "PlaybackState", "playbackState", "mrPlaybackState");
        if (playbackState instanceof Number) {
            long state = ((Number) playbackState).longValue();
            if (state == 1L) {
                rate = 1.0f;
            } else if (state == 2L || state == 3L) {
                rate = 0.0f;
            }
        }
        byte[] artwork = bytes(first(values, "ArtworkData", "kMRMediaRemoteNowPlayingInfoArtworkData"));
        boolean replace = "replace".equals(String.valueOf(outer.get("mergePolicy")));
        if (artwork == null && previous != null && !replace) {
            artwork = previous.artwork;
        }
        String mime = string(first(values, "ArtworkMIMEType", "kMRMediaRemoteNowPlayingInfoArtworkMIMEType"),
                previous == null ? null : previous.artworkMimeType);
        if (replace && artwork == null) {
            mime = null;
        }
        return new NowPlayingInfo(title, artist, album, duration, elapsed, rate, mime, artwork);
    }

    private static Object first(Map<String, Object> map, String... names) {
        for (String name : names) {
            if (map.containsKey(name)) {
                return map.get(name);
            }
        }
        return null;
    }

    private static String text(byte[] data, int offset, int length) {
        return new String(data, offset, length, UTF8).trim();
    }

    private static long integer(byte[] data, int offset, int length) {
        long value = 0;
        for (int i = 0; i < length && i < 8; i++) {
            value = (value << 8) | (data[offset + i] & 0xFFL);
        }
        return value;
    }

    private static String string(Object value, String fallback) {
        return value instanceof String ? (String) value : fallback;
    }

    private static double number(Object value, double fallback) {
        return value instanceof Number ? ((Number) value).doubleValue() : fallback;
    }

    private static byte[] bytes(Object value) {
        return value instanceof byte[] ? (byte[]) value : null;
    }
}
