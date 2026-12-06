package org.cosinus.launchertv.airplay.protocol;

import org.bouncycastle.crypto.generators.HKDFBytesGenerator;
import org.bouncycastle.crypto.digests.SHA512Digest;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.HKDFParameters;
import org.bouncycastle.crypto.params.KeyParameter;

import java.nio.charset.Charset;

/** Small HAP cryptographic helpers backed by the Apache licensed BC provider. */
final class HapCrypto {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private HapCrypto() {
    }

    static byte[] hkdf(byte[] input, String salt, String info, int length) {
        HKDFBytesGenerator generator = new HKDFBytesGenerator(new SHA512Digest());
        generator.init(new HKDFParameters(input, salt.getBytes(UTF8), info.getBytes(UTF8)));
        byte[] output = new byte[length];
        generator.generateBytes(output, 0, output.length);
        return output;
    }

    /** Derives the optional AirPlay 2 MediaDataControl direction keys. */
    static byte[][] mediaDataControlKeys(byte[] sharedSecret, long seed) {
        String salt = "DataStream-Salt" + MediaKeys.unsignedDecimal(seed);
        return new byte[][]{
                hkdf(sharedSecret, salt, "DataStream-Output-Encryption-Key", 32),
                hkdf(sharedSecret, salt, "DataStream-Input-Encryption-Key", 32)
        };
    }

    /** Direction keys for the AirPlay 2 type 130 MediaRemote data channel. */
    static byte[][] mediaRemoteDataStreamKeys(byte[] sharedSecret, long seed) {
        return mediaDataControlKeys(sharedSecret, seed);
    }

    static byte[] nonce(String tag) {
        byte[] nonce = new byte[12];
        byte[] text = tag.getBytes(UTF8);
        System.arraycopy(text, 0, nonce, 4, Math.min(8, text.length));
        return nonce;
    }

    static byte[] chachaEncrypt(byte[] key, String tag, byte[] plaintext) {
        ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
        cipher.init(true, new AEADParameters(new KeyParameter(key), 128, nonce(tag)));
        byte[] output = new byte[cipher.getOutputSize(plaintext.length)];
        int count = cipher.processBytes(plaintext, 0, plaintext.length, output, 0);
        try {
            cipher.doFinal(output, count);
        } catch (Exception error) {
            throw new IllegalStateException("HAP ChaCha20 encryption failed", error);
        }
        return output;
    }

    static byte[] chachaDecrypt(byte[] key, String tag, byte[] ciphertext) {
        try {
            ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
            cipher.init(false, new AEADParameters(new KeyParameter(key), 128, nonce(tag)));
            byte[] output = new byte[cipher.getOutputSize(ciphertext.length)];
            int count = cipher.processBytes(ciphertext, 0, ciphertext.length, output, 0);
            count += cipher.doFinal(output, count);
            byte[] result = new byte[count];
            System.arraycopy(output, 0, result, 0, count);
            return result;
        } catch (Exception error) {
            throw new IllegalArgumentException("HAP ChaCha20 authentication failed", error);
        }
    }

    static byte[] concatenate(byte[]... values) {
        int length = 0;
        for (byte[] value : values) {
            length += value.length;
        }
        byte[] output = new byte[length];
        int offset = 0;
        for (byte[] value : values) {
            System.arraycopy(value, 0, output, offset, value.length);
            offset += value.length;
        }
        return output;
    }
}
