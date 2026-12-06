package org.cosinus.launchertv.airplay.protocol;

import org.bouncycastle.crypto.modes.GCMBlockCipher;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;

import java.math.BigInteger;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Apple legacy /pair-setup-pin pairing.
 *
 * <p>This is deliberately separate from HAP Pair-Setup. Older AirPlay clients use
 * RFC 5054's 2048-bit group with SHA-1 and Apple's two-counter 40-byte session key,
 * followed by a small AES-GCM exchange of the two Ed25519 public keys.</p>
 */
final class LegacyPinPairing {
    static final class Result {
        final Map<String, Object> response;
        final boolean complete;
        final boolean failed;

        Result(Map<String, Object> response, boolean complete, boolean failed) {
            this.response = response;
            this.complete = complete;
            this.failed = failed;
        }
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final BigInteger G = BigInteger.valueOf(2);
    private static final int N_BYTES = 256;
    private static final BigInteger N = new BigInteger(
            "AC6BDB41324A9A9BF166DE5E1389582FAF72B6651987EE07FC3192943DB56050"
                    + "A37329CBB4A099ED8193E0757767A13DD52312AB4B03310DCD7F48A9DA04FD50"
                    + "E8083969EDB767B0CF6095179A163AB3661A05FBD5FAAAE82918A9962F0B93B8"
                    + "55F97993EC975EEAA80D740ADBF4FF747359D041D5C33EA71D281E446B14773B"
                    + "CA97B43A23FB801676BD207A436C6481F1D2B9078717461A5B9D32E688F87748"
                    + "544523B524B0D57D5EA77A2775D2ECFA032CFBDBF52FB3786160279004E57AE6"
                    + "AF874E7303CE53299CCC041C7BC308D82A5698F3A8D0C38271AE35F8E9DBFBB6"
                    + "94B5C803D89F7AE435DE236D525F54759B65E372FCD68EF20FA7111F9E4AFF73", 16);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String pin;
    private final byte[] accessoryPublicKey;
    private String username = "";
    private byte[] salt;
    private BigInteger serverPrivate;
    private BigInteger serverPublic;
    private byte[] serverPublicBytes;
    private BigInteger verifier;
    private byte[] sessionKey;

    LegacyPinPairing(String pin, byte[] accessoryPublicKey) {
        this.pin = pin;
        this.accessoryPublicKey = accessoryPublicKey.clone();
    }

    /** Generates the four digit code shown on the receiver during legacy pairing. */
    static String randomPin() {
        return String.format(java.util.Locale.US, "%04d", RANDOM.nextInt(10000));
    }

    Result handle(Map<String, Object> plist) {
        if (plist.containsKey("epk") && plist.containsKey("authTag")) {
            return step3(plist);
        }
        if (plist.containsKey("pk") && plist.containsKey("proof")) {
            return step2(plist);
        }
        if ("pin".equals(plist.get("method")) || plist.containsKey("user")) {
            return step1(plist);
        }
        return failed("unrecognised request");
    }

    private Result step1(Map<String, Object> plist) {
        Object user = plist.get("user");
        username = user instanceof String ? (String) user : "";
        salt = new byte[16];
        RANDOM.nextBytes(salt);
        if (salt[0] == 0) {
            salt[0] = 1;
        }
        byte[] xHash = sha1(salt, sha1((username + ":" + pin).getBytes(UTF8)));
        BigInteger x = new BigInteger(1, xHash);
        verifier = G.modPow(x, N);
        serverPrivate = new BigInteger(256, RANDOM);
        BigInteger k = new BigInteger(1, sha1(pad(N), pad(G)));
        serverPublic = k.multiply(verifier).add(G.modPow(serverPrivate, N)).mod(N);
        serverPublicBytes = toBytes(serverPublic);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("pk", serverPublicBytes);
        response.put("salt", salt);
        ReceiverLog.i("LegacyPinPairing", "pair-setup-pin SRP challenge prepared");
        return new Result(response, false, false);
    }

    private Result step2(Map<String, Object> plist) {
        byte[] aBytes = bytes(plist.get("pk"));
        byte[] clientProof = bytes(plist.get("proof"));
        if (aBytes == null || clientProof == null || serverPublic == null) {
            return failed("missing SRP proof");
        }
        BigInteger a = new BigInteger(1, aBytes);
        if (a.signum() == 0 || a.mod(N).signum() == 0) {
            return failed("invalid SRP public key");
        }
        byte[] aCanonical = toBytes(a);
        BigInteger u = new BigInteger(1, sha1(pad(a), pad(serverPublic)));
        BigInteger shared = a.multiply(verifier.modPow(u, N)).modPow(serverPrivate, N);
        byte[] key = sessionKey(toBytes(shared));
        byte[] expected = sha1(hNxorHg(), sha1(username.getBytes(UTF8)), salt,
                aCanonical, serverPublicBytes, key);
        if (!MessageDigest.isEqual(expected, clientProof)) {
            return failed("SRP proof mismatch");
        }
        sessionKey = key;
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("proof", sha1(aCanonical, clientProof, key));
        ReceiverLog.i("LegacyPinPairing", "pair-setup-pin PIN proof verified");
        return new Result(response, false, false);
    }

    private Result step3(Map<String, Object> plist) {
        byte[] encryptedKey = bytes(plist.get("epk"));
        byte[] authTag = bytes(plist.get("authTag"));
        if (encryptedKey == null || authTag == null || sessionKey == null) {
            return failed("key exchange before SRP proof");
        }
        byte[] aesKey = Arrays.copyOf(sha512("Pair-Setup-AES-Key".getBytes(UTF8), sessionKey), 16);
        byte[] aesIv = Arrays.copyOf(sha512("Pair-Setup-AES-IV".getBytes(UTF8), sessionKey), 16);
        incrementIv(aesIv);
        byte[] clientKey;
        try {
            clientKey = gcm(false, aesKey, aesIv, concatenate(encryptedKey, authTag));
        } catch (Exception error) {
            ReceiverLog.w("LegacyPinPairing", "pair-setup-pin client key authentication failed", error);
            return failed("client key authentication failed");
        }
        if (clientKey.length != 32) {
            return failed("invalid client key length");
        }
        incrementIv(aesIv);
        try {
            byte[] encryptedAccessory = gcm(true, aesKey, aesIv, accessoryPublicKey);
            int split = encryptedAccessory.length - 16;
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("epk", Arrays.copyOf(encryptedAccessory, split));
            response.put("authTag", Arrays.copyOfRange(encryptedAccessory, split, encryptedAccessory.length));
            ReceiverLog.i("LegacyPinPairing", "pair-setup-pin key exchange complete");
            return new Result(response, true, false);
        } catch (Exception error) {
            ReceiverLog.w("LegacyPinPairing", "pair-setup-pin accessory key encryption failed", error);
            return failed("accessory key encryption failed");
        }
    }

    private static byte[] gcm(boolean encrypt, byte[] key, byte[] iv, byte[] input) throws Exception {
        GCMBlockCipher cipher = new GCMBlockCipher(new AESEngine());
        cipher.init(encrypt, new AEADParameters(new KeyParameter(key), 128, iv));
        byte[] output = new byte[cipher.getOutputSize(input.length)];
        int count = cipher.processBytes(input, 0, input.length, output, 0);
        count += cipher.doFinal(output, count);
        return Arrays.copyOf(output, count);
    }

    private static Result failed(String reason) {
        ReceiverLog.w("LegacyPinPairing", "pair-setup-pin rejected: " + reason);
        return new Result(null, false, true);
    }

    private static byte[] bytes(Object value) {
        return value instanceof byte[] ? (byte[]) value : null;
    }

    private static byte[] sessionKey(byte[] shared) {
        return concatenate(sha1(shared, new byte[]{0, 0, 0, 0}),
                sha1(shared, new byte[]{0, 0, 0, 1}));
    }

    private static byte[] hNxorHg() {
        byte[] hn = sha1(toBytes(N));
        byte[] hg = sha1(toBytes(G));
        byte[] result = new byte[hn.length];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) (hn[i] ^ hg[i]);
        }
        return result;
    }

    private static byte[] sha1(byte[]... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            for (byte[] value : values) {
                digest.update(value);
            }
            return digest.digest();
        } catch (Exception error) {
            throw new IllegalStateException("SHA-1 unavailable", error);
        }
    }

    private static byte[] sha512(byte[]... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-512");
            for (byte[] value : values) {
                digest.update(value);
            }
            return digest.digest();
        } catch (Exception error) {
            throw new IllegalStateException("SHA-512 unavailable", error);
        }
    }

    private static byte[] toBytes(BigInteger value) {
        byte[] source = value.toByteArray();
        return source.length > 1 && source[0] == 0
                ? Arrays.copyOfRange(source, 1, source.length) : source;
    }

    private static byte[] pad(BigInteger value) {
        byte[] source = toBytes(value);
        if (source.length >= N_BYTES) {
            return source;
        }
        byte[] result = new byte[N_BYTES];
        System.arraycopy(source, 0, result, N_BYTES - source.length, source.length);
        return result;
    }

    private static void incrementIv(byte[] iv) {
        for (int i = iv.length - 1; i >= 0; i--) {
            iv[i]++;
            if (iv[i] != 0) {
                return;
            }
        }
    }

    private static byte[] concatenate(byte[]... values) {
        int length = 0;
        for (byte[] value : values) {
            length += value.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] value : values) {
            System.arraycopy(value, 0, result, offset, value.length);
            offset += value.length;
        }
        return result;
    }
}
