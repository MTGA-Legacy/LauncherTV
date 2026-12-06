package org.cosinus.launchertv.airplay.protocol;

import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.agreement.X25519Agreement;
import org.bouncycastle.crypto.agreement.srp.SRP6Server;
import org.bouncycastle.crypto.agreement.srp.SRP6StandardGroups;
import org.bouncycastle.crypto.agreement.srp.SRP6VerifierGenerator;
import org.bouncycastle.crypto.digests.SHA512Digest;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.SRP6GroupParameters;
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

import java.math.BigInteger;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/** HAP Pair-Setup and Pair-Verify state machine for AirPlay 2. */
final class HapPairing {
    interface Store {
        byte[] find(byte[] identifier);

        void save(byte[] identifier, byte[] publicKey);
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String USERNAME = "Pair-Setup";
    private static final String FALLBACK_PIN = "3939";
    private static final int TRANSIENT_FLAG = 0x10;
    private static final SRP6GroupParameters GROUP = SRP6StandardGroups.rfc5054_3072;
    private static final BigInteger N = GROUP.getN();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Ed25519PrivateKeyParameters identityPrivate;
    private final Ed25519PublicKeyParameters identityPublic;
    private final byte[] pairingIdentifier;
    private final Store store;
    /** PIN selected by the receiver for the current visible pairing attempt. */
    private volatile String pin = FALLBACK_PIN;

    private SRP6Server srp;
    private byte[] salt;
    private byte[] serverB;
    private byte[] srpKey;
    private X25519PrivateKeyParameters verifyPrivate;
    private byte[] verifyClientPublic;
    private byte[] verifyServerPublic;
    private byte[] verifySharedSecret;
    private byte[] verifyKey;
    private byte[][] pendingSessionKeys;
    private boolean transientPairing;
    private volatile boolean pairingComplete;

    HapPairing(byte[] identitySeed, String pairingIdentifier, Store store) {
        identityPrivate = new Ed25519PrivateKeyParameters(identitySeed, 0);
        identityPublic = identityPrivate.generatePublicKey();
        this.pairingIdentifier = pairingIdentifier.getBytes(UTF8);
        this.store = store;
    }

    synchronized byte[] handlePairSetup(byte[] body) {
        return handlePairSetup(body, false);
    }

    synchronized byte[] handlePairSetup(byte[] body, boolean transientHint) {
        Map<Integer, byte[]> values = HapTlv8.decode(body);
        int state = firstByte(values.get(HapTlv8.STATE));
        try {
            if (state == 0 || state == 1) {
                transientPairing = transientHint || hasTransientFlag(values.get(HapTlv8.FLAGS));
                return pairSetupM2();
            }
            if (state == 3) {
                return pairSetupM4(values);
            }
            if (state == 5) {
                return pairSetupM6(values);
            }
        } catch (Exception error) {
            ReceiverLog.w("HapPairing", "Pair-Setup failed", error);
        }
        return HapTlv8.withError(Math.max(1, state + 1), 2);
    }

    /** Applies the PIN shown by the receiver before the SRP challenge is created. */
    synchronized void setPin(String pin) {
        if (pin != null && pin.length() == 4) {
            this.pin = pin;
        }
    }

    /** Returns and clears the completion marker for the current HAP pairing. */
    synchronized boolean consumePairingComplete() {
        boolean complete = pairingComplete;
        pairingComplete = false;
        return complete;
    }

    synchronized byte[] handlePairVerify(byte[] body) {
        Map<Integer, byte[]> values = HapTlv8.decode(body);
        int state = firstByte(values.get(HapTlv8.STATE));
        try {
            if (state == 1) {
                return pairVerifyM2(values);
            }
            if (state == 3) {
                return pairVerifyM4(values);
            }
        } catch (RuntimeException error) {
            ReceiverLog.w("HapPairing", "Pair-Verify failed", error);
        }
        return HapTlv8.withError(Math.max(1, state + 1), 2);
    }

    synchronized byte[][] consumeSessionKeys() {
        byte[][] result = pendingSessionKeys;
        pendingSessionKeys = null;
        return result;
    }

    synchronized byte[] sharedSecret() {
        if (verifySharedSecret != null) {
            return verifySharedSecret.clone();
        }
        return transientPairing && srpKey != null ? srpKey.clone() : null;
    }

    /**
     * Event channel keys from the receiver's point of view. The server stores
     * the outgoing key first and the incoming key second, matching the control
     * channel handoff in {@link AirPlayServer.Connection}.
     */
    synchronized byte[][] eventSessionKeys() {
        byte[] secret = verifySharedSecret;
        if (secret == null && transientPairing) {
            secret = srpKey;
        }
        if (secret == null) {
            return null;
        }
        return new byte[][]{
                // Receiver -> sender (our write direction).
                HapCrypto.hkdf(secret, "Events-Salt", "Events-Write-Encryption-Key", 32),
                // Sender -> receiver (our read direction).
                HapCrypto.hkdf(secret, "Events-Salt", "Events-Read-Encryption-Key", 32)
        };
    }

    private byte[] pairSetupM2() {
        pairingComplete = false;
        salt = new byte[16];
        RANDOM.nextBytes(salt);
        SRP6VerifierGenerator generator = new SRP6VerifierGenerator();
        generator.init(GROUP, new SHA512Digest());
        BigInteger verifier = generator.generateVerifier(salt, USERNAME.getBytes(UTF8), pin.getBytes(UTF8));
        srp = new SRP6Server();
        srp.init(GROUP, verifier, new SHA512Digest(), RANDOM);
        serverB = pad(srp.generateServerCredentials());
        Map<Integer, byte[]> response = new LinkedHashMap<Integer, byte[]>();
        response.put(HapTlv8.STATE, new byte[]{2});
        response.put(HapTlv8.SALT, salt);
        response.put(HapTlv8.PUBLIC_KEY, serverB);
        return HapTlv8.encode(response);
    }

    private byte[] pairSetupM4(Map<Integer, byte[]> values) throws Exception {
        if (srp == null || values.get(HapTlv8.PUBLIC_KEY) == null || values.get(HapTlv8.PROOF) == null) {
            return HapTlv8.withError(4, 2);
        }
        BigInteger clientA = new BigInteger(1, values.get(HapTlv8.PUBLIC_KEY));
        BigInteger shared = srp.calculateSecret(clientA);
        srpKey = sha512(pad(shared));
        byte[] expected = sha512(xor(sha512(pad(N)), sha512(pad(GROUP.getG()))),
                sha512(USERNAME.getBytes(UTF8)), salt, pad(clientA), serverB, srpKey);
        if (!MessageDigest.isEqual(expected, values.get(HapTlv8.PROOF))) {
            return HapTlv8.withError(4, 2);
        }
        if (transientPairing) {
            pairingComplete = true;
            pendingSessionKeys = new byte[][]{
                    HapCrypto.hkdf(srpKey, "Control-Salt", "Control-Read-Encryption-Key", 32),
                    HapCrypto.hkdf(srpKey, "Control-Salt", "Control-Write-Encryption-Key", 32)
            };
            Map<Integer, byte[]> response = new LinkedHashMap<Integer, byte[]>();
            response.put(HapTlv8.STATE, new byte[]{4});
            response.put(HapTlv8.PROOF, sha512(pad(clientA), values.get(HapTlv8.PROOF), srpKey));
            return HapTlv8.encode(response);
        }
        Map<Integer, byte[]> response = new LinkedHashMap<Integer, byte[]>();
        response.put(HapTlv8.STATE, new byte[]{4});
        response.put(HapTlv8.PROOF, sha512(pad(clientA), values.get(HapTlv8.PROOF), srpKey));
        return HapTlv8.encode(response);
    }

    private byte[] pairSetupM6(Map<Integer, byte[]> values) {
        if (srpKey == null || values.get(HapTlv8.ENCRYPTED_DATA) == null) {
            return HapTlv8.withError(6, 2);
        }
        byte[] encryptionKey = HapCrypto.hkdf(srpKey, "Pair-Setup-Encrypt-Salt",
                "Pair-Setup-Encrypt-Info", 32);
        Map<Integer, byte[]> controller = HapTlv8.decode(HapCrypto.chachaDecrypt(
                encryptionKey, "PS-Msg05", values.get(HapTlv8.ENCRYPTED_DATA)));
        byte[] identifier = controller.get(HapTlv8.IDENTIFIER);
        byte[] publicKey = controller.get(HapTlv8.PUBLIC_KEY);
        byte[] controllerSignature = controller.get(HapTlv8.SIGNATURE);
        if (identifier == null || publicKey == null || publicKey.length != 32
                || controllerSignature == null || controllerSignature.length != 64) {
            return HapTlv8.withError(6, 2);
        }
        byte[] controllerSignKey = HapCrypto.hkdf(srpKey, "Pair-Setup-Controller-Sign-Salt",
                "Pair-Setup-Controller-Sign-Info", 32);
        if (!verify(new Ed25519PublicKeyParameters(publicKey, 0),
                HapCrypto.concatenate(controllerSignKey, identifier, publicKey), controllerSignature)) {
            ReceiverLog.w("HapPairing", "Pair-Setup controller signature verification failed");
            return HapTlv8.withError(6, 2);
        }
        if (store != null) {
            store.save(identifier, publicKey);
        }
        pairingComplete = true;
        byte[] signKey = HapCrypto.hkdf(srpKey, "Pair-Setup-Accessory-Sign-Salt",
                "Pair-Setup-Accessory-Sign-Info", 32);
        byte[] signature = sign(HapCrypto.concatenate(signKey, pairingIdentifier, identityPublic.getEncoded()));
        Map<Integer, byte[]> accessory = new LinkedHashMap<Integer, byte[]>();
        accessory.put(HapTlv8.IDENTIFIER, pairingIdentifier);
        accessory.put(HapTlv8.PUBLIC_KEY, identityPublic.getEncoded());
        accessory.put(HapTlv8.SIGNATURE, signature);
        Map<Integer, byte[]> response = new LinkedHashMap<Integer, byte[]>();
        response.put(HapTlv8.STATE, new byte[]{6});
        response.put(HapTlv8.ENCRYPTED_DATA, HapCrypto.chachaEncrypt(encryptionKey, "PS-Msg06",
                HapTlv8.encode(accessory)));
        return HapTlv8.encode(response);
    }

    private byte[] pairVerifyM2(Map<Integer, byte[]> values) {
        verifyClientPublic = values.get(HapTlv8.PUBLIC_KEY);
        if (verifyClientPublic == null || verifyClientPublic.length != 32) {
            return HapTlv8.withError(2, 2);
        }
        AsymmetricCipherKeyPair keyPair = generateX25519();
        verifyPrivate = (X25519PrivateKeyParameters) keyPair.getPrivate();
        X25519PublicKeyParameters publicKey = (X25519PublicKeyParameters) keyPair.getPublic();
        byte[] serverPublic = publicKey.getEncoded();
        verifyServerPublic = serverPublic;
        verifySharedSecret = agreement(verifyPrivate, verifyClientPublic);
        verifyKey = HapCrypto.hkdf(verifySharedSecret, "Pair-Verify-Encrypt-Salt",
                "Pair-Verify-Encrypt-Info", 32);
        byte[] message = HapCrypto.concatenate(serverPublic, pairingIdentifier, verifyClientPublic);
        Map<Integer, byte[]> signed = new LinkedHashMap<Integer, byte[]>();
        signed.put(HapTlv8.IDENTIFIER, pairingIdentifier);
        signed.put(HapTlv8.SIGNATURE, sign(message));
        Map<Integer, byte[]> response = new LinkedHashMap<Integer, byte[]>();
        response.put(HapTlv8.STATE, new byte[]{2});
        response.put(HapTlv8.PUBLIC_KEY, serverPublic);
        response.put(HapTlv8.ENCRYPTED_DATA, HapCrypto.chachaEncrypt(verifyKey, "PV-Msg02",
                HapTlv8.encode(signed)));
        return HapTlv8.encode(response);
    }

    private byte[] pairVerifyM4(Map<Integer, byte[]> values) {
        if (verifyKey == null || verifyClientPublic == null || verifySharedSecret == null
                || values.get(HapTlv8.ENCRYPTED_DATA) == null) {
            return HapTlv8.withError(4, 2);
        }
        Map<Integer, byte[]> signed = HapTlv8.decode(HapCrypto.chachaDecrypt(verifyKey, "PV-Msg03",
                values.get(HapTlv8.ENCRYPTED_DATA)));
        byte[] clientIdentifier = signed.get(HapTlv8.IDENTIFIER);
        byte[] clientSignature = signed.get(HapTlv8.SIGNATURE);
        byte[] controllerPublicKey = clientIdentifier == null || store == null
                ? null : store.find(clientIdentifier);
        if (clientIdentifier == null || clientSignature == null || controllerPublicKey == null
                || controllerPublicKey.length != 32
                || !verify(new Ed25519PublicKeyParameters(controllerPublicKey, 0),
                HapCrypto.concatenate(verifyClientPublic, clientIdentifier, verifyServerPublic), clientSignature)) {
            return HapTlv8.withError(4, 2);
        }
        pendingSessionKeys = new byte[][]{
                HapCrypto.hkdf(verifySharedSecret, "Control-Salt", "Control-Read-Encryption-Key", 32),
                HapCrypto.hkdf(verifySharedSecret, "Control-Salt", "Control-Write-Encryption-Key", 32)
        };
        return HapTlv8.state(4);
    }

    private static AsymmetricCipherKeyPair generateX25519() {
        org.bouncycastle.crypto.generators.X25519KeyPairGenerator generator =
                new org.bouncycastle.crypto.generators.X25519KeyPairGenerator();
        generator.init(new X25519KeyGenerationParameters(RANDOM));
        return generator.generateKeyPair();
    }

    private static byte[] agreement(X25519PrivateKeyParameters privateKey, byte[] publicKey) {
        X25519Agreement agreement = new X25519Agreement();
        agreement.init(privateKey);
        byte[] result = new byte[agreement.getAgreementSize()];
        agreement.calculateAgreement(new X25519PublicKeyParameters(publicKey, 0), result, 0);
        return result;
    }

    private byte[] sign(byte[] message) {
        Ed25519Signer signer = new Ed25519Signer();
        signer.init(true, identityPrivate);
        signer.update(message, 0, message.length);
        return signer.generateSignature();
    }

    private static boolean verify(Ed25519PublicKeyParameters key, byte[] message, byte[] signature) {
        Ed25519Signer verifier = new Ed25519Signer();
        verifier.init(false, key);
        verifier.update(message, 0, message.length);
        return verifier.verifySignature(signature);
    }

    private static int firstByte(byte[] value) {
        return value == null || value.length == 0 ? 0 : value[0] & 0xff;
    }

    private static boolean hasTransientFlag(byte[] value) {
        return value != null && value.length > 0 && (value[0] & TRANSIENT_FLAG) != 0;
    }

    private static byte[] pad(BigInteger value) {
        byte[] source = value.toByteArray();
        int length = (N.bitLength() + 7) / 8;
        byte[] result = new byte[length];
        int sourceOffset = Math.max(0, source.length - length);
        int copyLength = Math.min(length, source.length);
        System.arraycopy(source, sourceOffset, result, length - copyLength, copyLength);
        return result;
    }

    private static byte[] sha512(byte[]... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-512");
            for (byte[] value : values) {
                digest.update(value);
            }
            return digest.digest();
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static byte[] xor(byte[] first, byte[] second) {
        byte[] result = new byte[Math.min(first.length, second.length)];
        for (int index = 0; index < result.length; index++) {
            result[index] = (byte) (first[index] ^ second[index]);
        }
        return result;
    }

}
