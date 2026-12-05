package org.cosinus.launchertv.airplay.protocol;

import java.math.BigInteger;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;

/** Key derivation and decryption for the mirroring (AES-CTR) and audio (AES-CBC) streams. */
public final class MediaKeys {

    private static final Charset UTF_8 = Charset.forName("UTF-8");

    private MediaKeys() {
    }

    /**
     * Hashes the FairPlay AES key with the pairing secret, as AirPlay does whenever pair-verify ran.
     */
    public static byte[] sessionKey(byte[] fairPlayKey, byte[] sharedSecret) throws Exception {
        if (sharedSecret == null) {
            return fairPlayKey.clone();
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-512");
        digest.update(fairPlayKey);
        digest.update(sharedSecret);
        return Arrays.copyOf(digest.digest(), 16);
    }

    /** Formats a 64-bit plist integer as the unsigned decimal string AirPlay uses. */
    public static String unsignedDecimal(long value) {
        if (value >= 0) {
            return Long.toString(value);
        }
        return new BigInteger(1, new byte[]{
                (byte) (value >>> 56), (byte) (value >>> 48), (byte) (value >>> 40), (byte) (value >>> 32),
                (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value}).toString();
    }

    /** AES-128-CTR keystream for the mirroring TCP stream; state carries across packets. */
    public static final class MirrorDecryptor {
        private final Cipher blockCipher;
        private final byte[] counter;
        private final byte[] keystream = new byte[16];
        private int keystreamPosition = 16;
        private byte[] counterBlocks = new byte[0];
        private byte[] keystreamBlocks = new byte[0];

        public MirrorDecryptor(byte[] sessionKey, long streamConnectionId) throws Exception {
            String connection = unsignedDecimal(streamConnectionId);
            MessageDigest digest = MessageDigest.getInstance("SHA-512");
            digest.update(("AirPlayStreamKey" + connection).getBytes(UTF_8));
            digest.update(sessionKey, 0, 16);
            byte[] key = Arrays.copyOf(digest.digest(), 16);
            digest.update(("AirPlayStreamIV" + connection).getBytes(UTF_8));
            digest.update(sessionKey, 0, 16);
            counter = Arrays.copyOf(digest.digest(), 16);

            blockCipher = Cipher.getInstance("AES/ECB/NoPadding");
            blockCipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        }

        public void decrypt(byte[] data, int offset, int length) throws Exception {
            int position = offset;
            int end = offset + length;
            while (position < end && keystreamPosition < 16) {
                data[position++] ^= keystream[keystreamPosition++];
            }
            int remaining = end - position;
            if (remaining == 0) {
                return;
            }
            int blocks = (remaining + 15) / 16;
            int bytes = blocks * 16;
            if (counterBlocks.length < bytes) {
                counterBlocks = new byte[bytes];
                keystreamBlocks = new byte[bytes];
            }
            for (int block = 0; block < blocks; block++) {
                System.arraycopy(counter, 0, counterBlocks, block * 16, 16);
                incrementCounter();
            }
            blockCipher.doFinal(counterBlocks, 0, bytes, keystreamBlocks, 0);
            for (int i = 0; i < remaining; i++) {
                data[position + i] ^= keystreamBlocks[i];
            }
            int used = remaining % 16;
            if (used != 0) {
                System.arraycopy(keystreamBlocks, bytes - 16, keystream, 0, 16);
                keystreamPosition = used;
            } else {
                keystreamPosition = 16;
            }
        }

        private void incrementCounter() {
            for (int i = 15; i >= 0; i--) {
                counter[i]++;
                if (counter[i] != 0) {
                    break;
                }
            }
        }
    }

    /** AES-128-CBC per RTP packet with a fixed IV; a trailing partial block is sent in clear. */
    public static final class AudioDecryptor {
        private final Cipher cipher;
        private final SecretKeySpec key;
        private final IvParameterSpec iv;
        private final boolean chacha;

        public AudioDecryptor(byte[] sessionKey, byte[] initializationVector) throws Exception {
            cipher = Cipher.getInstance("AES/CBC/NoPadding");
            key = new SecretKeySpec(sessionKey, "AES");
            iv = new IvParameterSpec(initializationVector);
            chacha = false;
        }

        /** Native AirPlay 2 realtime audio uses the per-packet stream key and nonce. */
        public AudioDecryptor(byte[] streamKey, boolean chacha) throws Exception {
            if (streamKey == null || streamKey.length < 32) {
                throw new IllegalArgumentException("AirPlay 2 ChaCha audio key must be at least 32 bytes");
            }
            cipher = null;
            // SRP transient pairing exposes a 64-byte secret in some senders, while
            // ChaCha20-Poly1305 always uses exactly the first 32 bytes as its key.
            // Copying also prevents a mutable plist buffer from changing the key
            // after the stream has been created.
            key = new SecretKeySpec(Arrays.copyOf(streamKey, 32), "ChaCha20");
            iv = null;
            this.chacha = chacha;
        }

        public boolean isChaCha() {
            return chacha;
        }

        public void decrypt(byte[] data, int offset, int length) throws Exception {
            if (chacha) {
                throw new IllegalStateException("ChaCha20 audio requires RTP metadata");
            }
            int encryptedLength = length / 16 * 16;
            if (encryptedLength == 0) {
                return;
            }
            cipher.init(Cipher.DECRYPT_MODE, key, iv);
            byte[] plain = cipher.doFinal(data, offset, encryptedLength);
            System.arraycopy(plain, 0, data, offset, encryptedLength);
        }

        public void decrypt(byte[] data, int offset, int length, byte[] tag, byte[] nonce, byte[] aad)
                throws Exception {
            if (!chacha) {
                decrypt(data, offset, length);
                return;
            }
            if (tag == null || nonce == null || aad == null) {
                throw new IllegalArgumentException("Missing AirPlay 2 RTP authentication data");
            }
            byte[] encrypted = new byte[length + tag.length];
            System.arraycopy(data, offset, encrypted, 0, length);
            System.arraycopy(tag, 0, encrypted, length, tag.length);
            ChaCha20Poly1305 aead = new ChaCha20Poly1305();
            aead.init(false, new AEADParameters(new KeyParameter(key.getEncoded()), 128,
                    audioNonce(nonce), aad));
            byte[] plain = new byte[aead.getOutputSize(encrypted.length)];
            int count = aead.processBytes(encrypted, 0, encrypted.length, plain, 0);
            count += aead.doFinal(plain, count);
            if (count != length) {
                throw new IllegalStateException("Unexpected AirPlay 2 RTP plaintext length " + count);
            }
            System.arraycopy(plain, 0, data, offset, count);
        }

        private static byte[] audioNonce(byte[] nonce) {
            if (nonce.length == 12) {
                return nonce;
            }
            if (nonce.length != 8) {
                throw new IllegalArgumentException("AirPlay 2 audio nonce must be 8 bytes");
            }
            byte[] result = new byte[12];
            System.arraycopy(nonce, 0, result, 4, nonce.length);
            return result;
        }
    }
}
