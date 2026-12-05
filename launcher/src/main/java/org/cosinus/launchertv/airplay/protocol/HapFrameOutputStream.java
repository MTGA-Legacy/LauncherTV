package org.cosinus.launchertv.airplay.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;

/** Buffers one HTTP/RTSP response and emits it as HAP encrypted frames. */
final class HapFrameOutputStream extends OutputStream {
    private static final int MAXIMUM_BLOCK = 1024;

    private final OutputStream output;
    private final byte[] key;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private long counter;

    HapFrameOutputStream(OutputStream output, byte[] key) {
        this.output = output;
        this.key = key.clone();
    }

    @Override
    public void write(int value) {
        pending.write(value);
    }

    @Override
    public void write(byte[] buffer, int offset, int length) {
        pending.write(buffer, offset, length);
    }

    @Override
    public void flush() throws IOException {
        byte[] bytes = pending.toByteArray();
        pending.reset();
        int offset = 0;
        while (offset < bytes.length) {
            int length = Math.min(MAXIMUM_BLOCK, bytes.length - offset);
            writeFrame(bytes, offset, length);
            offset += length;
        }
        output.flush();
    }

    private void writeFrame(byte[] bytes, int offset, int length) throws IOException {
        byte[] lengthBytes = new byte[]{(byte) length, (byte) (length >>> 8)};
        ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
        cipher.init(true, new AEADParameters(new KeyParameter(key), 128, nonce(counter++)));
        cipher.processAADBytes(lengthBytes, 0, lengthBytes.length);
        byte[] encrypted = new byte[cipher.getOutputSize(length)];
        int count = cipher.processBytes(bytes, offset, length, encrypted, 0);
        try {
            count += cipher.doFinal(encrypted, count);
        } catch (Exception error) {
            throw new IOException("HAP frame encryption failed", error);
        }
        output.write(lengthBytes);
        output.write(encrypted, 0, count);
    }

    private byte[] nonce(long value) {
        byte[] nonce = new byte[12];
        for (int index = 0; index < 8; index++) {
            nonce[4 + index] = (byte) (value >>> (index * 8));
        }
        return nonce;
    }
}
