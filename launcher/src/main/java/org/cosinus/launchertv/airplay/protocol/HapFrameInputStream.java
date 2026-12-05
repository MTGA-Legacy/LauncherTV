package org.cosinus.launchertv.airplay.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;

/** Decrypts HAP control frames after pair-verify. */
final class HapFrameInputStream extends InputStream {
    private static final int MAXIMUM_BLOCK = 1024;

    private final InputStream input;
    private final byte[] key;
    private long counter;
    private byte[] plain = new byte[0];
    private int offset;

    HapFrameInputStream(InputStream input, byte[] key) {
        this.input = input;
        this.key = key.clone();
    }

    @Override
    public int read() throws IOException {
        if (!ensurePlain()) {
            return -1;
        }
        return plain[offset++] & 0xff;
    }

    @Override
    public int read(byte[] buffer, int start, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        if (!ensurePlain()) {
            return -1;
        }
        int count = Math.min(length, plain.length - offset);
        System.arraycopy(plain, offset, buffer, start, count);
        offset += count;
        return count;
    }

    private boolean ensurePlain() throws IOException {
        if (offset < plain.length) {
            return true;
        }
        byte[] lengthBytes = readFully(2);
        if (lengthBytes == null) {
            return false;
        }
        int length = (lengthBytes[0] & 0xff) | ((lengthBytes[1] & 0xff) << 8);
        if (length > MAXIMUM_BLOCK) {
            throw new IOException("HAP frame exceeds 1024 bytes");
        }
        byte[] encrypted = readFully(length + 16);
        if (encrypted == null) {
            throw new EOFException("HAP frame ended inside authentication tag");
        }
        ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
        cipher.init(false, new AEADParameters(new KeyParameter(key), 128, nonce(counter++)));
        cipher.processAADBytes(lengthBytes, 0, lengthBytes.length);
        plain = new byte[cipher.getOutputSize(encrypted.length)];
        try {
            int count = cipher.processBytes(encrypted, 0, encrypted.length, plain, 0);
            count += cipher.doFinal(plain, count);
            if (count != plain.length) {
                byte[] resized = new byte[count];
                System.arraycopy(plain, 0, resized, 0, count);
                plain = resized;
            }
        } catch (Exception error) {
            throw new IOException("HAP frame authentication failed", error);
        }
        offset = 0;
        return true;
    }

    private byte[] readFully(int length) throws IOException {
        byte[] result = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = input.read(result, offset, length - offset);
            if (count < 0) {
                return null;
            }
            offset += count;
        }
        return result;
    }

    private byte[] nonce(long value) {
        byte[] nonce = new byte[12];
        for (int index = 0; index < 8; index++) {
            nonce[4 + index] = (byte) (value >>> (index * 8));
        }
        return nonce;
    }
}
