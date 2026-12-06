package org.cosinus.launchertv.airplay.protocol;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * The small protobuf carried by AirPlay 2 updateMRNowPlayingClient.
 *
 * <p>Only the fields needed by a receiver are decoded. Unknown protobuf fields
 * are skipped so newer sender versions remain compatible with API 19.</p>
 */
final class MediaRemoteClient {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    final Integer processIdentifier;
    final String bundleIdentifier;
    final String parentApplicationBundleIdentifier;
    final Integer processUserIdentifier;
    final Integer nowPlayingVisibility;
    final String displayName;
    final List<String> bundleIdentifierHierarchy;

    private MediaRemoteClient(Integer processIdentifier, String bundleIdentifier,
            String parentApplicationBundleIdentifier, Integer processUserIdentifier,
            Integer nowPlayingVisibility, String displayName, List<String> hierarchy) {
        this.processIdentifier = processIdentifier;
        this.bundleIdentifier = bundleIdentifier;
        this.parentApplicationBundleIdentifier = parentApplicationBundleIdentifier;
        this.processUserIdentifier = processUserIdentifier;
        this.nowPlayingVisibility = nowPlayingVisibility;
        this.displayName = displayName;
        this.bundleIdentifierHierarchy = hierarchy;
    }

    static MediaRemoteClient parse(byte[] data) {
        if (data == null) {
            throw new IllegalArgumentException("Missing MediaRemote client protobuf");
        }
        try {
            ByteArrayInputStream input = new ByteArrayInputStream(data);
            Integer processIdentifier = null;
            String bundleIdentifier = null;
            String parentBundleIdentifier = null;
            Integer processUserIdentifier = null;
            Integer nowPlayingVisibility = null;
            String displayName = null;
            List<String> hierarchy = new ArrayList<>();
            while (input.available() > 0) {
                long key = readVarint(input);
                int field = (int) (key >>> 3);
                int wireType = (int) (key & 7L);
                if (field == 0) {
                    throw new IllegalArgumentException("Invalid MediaRemote client field");
                }
                if (wireType == 0) {
                    int value = (int) readVarint(input);
                    if (field == 1) {
                        processIdentifier = value;
                    } else if (field == 4) {
                        processUserIdentifier = value;
                    } else if (field == 5) {
                        nowPlayingVisibility = value;
                    }
                } else if (wireType == 2) {
                    byte[] value = readLengthDelimited(input);
                    String text = new String(value, UTF8);
                    if (field == 2) {
                        bundleIdentifier = text;
                    } else if (field == 3) {
                        parentBundleIdentifier = text;
                    } else if (field == 7) {
                        displayName = text;
                    } else if (field == 8) {
                        hierarchy.add(text);
                    }
                } else if (wireType == 1) {
                    skipFully(input, 8);
                } else if (wireType == 5) {
                    skipFully(input, 4);
                } else {
                    throw new IllegalArgumentException("Unsupported MediaRemote client wire type " + wireType);
                }
            }
            return new MediaRemoteClient(processIdentifier, bundleIdentifier, parentBundleIdentifier,
                    processUserIdentifier, nowPlayingVisibility, displayName, hierarchy);
        } catch (IOException error) {
            throw new IllegalArgumentException("Malformed MediaRemote client protobuf", error);
        }
    }

    String summary() {
        StringBuilder result = new StringBuilder();
        if (displayName != null && displayName.length() > 0) {
            result.append(displayName);
        }
        if (bundleIdentifier != null && bundleIdentifier.length() > 0) {
            if (result.length() > 0) {
                result.append(" (");
                result.append(bundleIdentifier);
                result.append(')');
            } else {
                result.append(bundleIdentifier);
            }
        }
        return result.length() == 0 ? "unknown" : result.toString();
    }

    private static long readVarint(ByteArrayInputStream input) throws IOException {
        long value = 0L;
        for (int shift = 0; shift < 64; shift += 7) {
            int next = input.read();
            if (next < 0) {
                throw new IOException("Truncated varint");
            }
            value |= (long) (next & 0x7F) << shift;
            if ((next & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("Varint is too long");
    }

    private static byte[] readLengthDelimited(ByteArrayInputStream input) throws IOException {
        long length = readVarint(input);
        if (length < 0 || length > input.available()) {
            throw new IOException("Length-delimited field exceeds protobuf");
        }
        byte[] value = new byte[(int) length];
        int offset = 0;
        while (offset < value.length) {
            int count = input.read(value, offset, value.length - offset);
            if (count < 0) {
                throw new IOException("Truncated length-delimited field");
            }
            offset += count;
        }
        return value;
    }

    private static void skipFully(ByteArrayInputStream input, int length) throws IOException {
        if (length < 0 || input.skip(length) != length) {
            throw new IOException("Truncated fixed-width field");
        }
    }
}
