/*
 * HAP TLV8 codec used by the AirPlay 2 pairing handshake.
 *
 * This is a small protocol codec written for the API19 receiver. It does not
 * depend on the Android parcel or JSON implementations, so it can be reused
 * by the control connection and by JVM protocol checks.
 */
package org.cosinus.launchertv.airplay.protocol;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/** Encodes and decodes HomeKit TLV8 values. */
final class HapTlv8 {
    private HapTlv8() {
    }

    static final int METHOD = 0x00;
    static final int IDENTIFIER = 0x01;
    static final int SALT = 0x02;
    static final int PUBLIC_KEY = 0x03;
    static final int PROOF = 0x04;
    static final int ENCRYPTED_DATA = 0x05;
    static final int STATE = 0x06;
    static final int ERROR = 0x07;
    static final int SIGNATURE = 0x0A;
    static final int FLAGS = 0x13;

    static Map<Integer, byte[]> decode(byte[] data) {
        Map<Integer, byte[]> values = new LinkedHashMap<Integer, byte[]>();
        int offset = 0;
        while (offset < data.length) {
            if (data.length - offset < 2) {
                throw new IllegalArgumentException("truncated HAP TLV8 header");
            }
            int type = data[offset++] & 0xff;
            int length = data[offset++] & 0xff;
            if (data.length - offset < length) {
                throw new IllegalArgumentException("truncated HAP TLV8 value");
            }
            byte[] value = new byte[length];
            System.arraycopy(data, offset, value, 0, length);
            offset += length;
            byte[] previous = values.get(type);
            values.put(type, previous == null ? value : append(previous, value));
        }
        return values;
    }

    static byte[] encode(Map<Integer, byte[]> values) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (Map.Entry<Integer, byte[]> entry : values.entrySet()) {
            byte[] value = entry.getValue() == null ? new byte[0] : entry.getValue();
            int offset = 0;
            do {
                int count = Math.min(255, value.length - offset);
                output.write(entry.getKey() & 0xff);
                output.write(count);
                if (count > 0) {
                    output.write(value, offset, count);
                    offset += count;
                }
            } while (offset < value.length);
        }
        return output.toByteArray();
    }

    static byte[] state(int state) {
        Map<Integer, byte[]> values = new LinkedHashMap<Integer, byte[]>();
        values.put(STATE, new byte[]{(byte) state});
        return encode(values);
    }

    static byte[] withError(int state, int error) {
        Map<Integer, byte[]> values = new LinkedHashMap<Integer, byte[]>();
        values.put(STATE, new byte[]{(byte) state});
        values.put(ERROR, new byte[]{(byte) error});
        return encode(values);
    }

    private static byte[] append(byte[] first, byte[] second) {
        byte[] result = new byte[first.length + second.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }
}
