package org.cosinus.launchertv.airplay;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;


/** Persistent receiver identity and user preferences. */
final class ReceiverSettings {

    private static final String FILE = "receiver_settings";
    private static final String KEY_NAME = "name";
    private static final String KEY_DEVICE_IDENTIFIER = "device_identifier";
    private static final String KEY_IDENTITY_SEED = "identity_seed";
    private static final String KEY_HAP_CONTROLLER_IDENTIFIER = "hap_controller_identifier";
    private static final String KEY_HAP_CONTROLLER_PUBLIC_KEY = "hap_controller_public_key";
    private static final String KEY_HAP_CONTROLLERS = "hap_controllers";
    private static final String KEY_START_ON_BOOT = "start_on_boot";
    private static final String KEY_VIDEO_HEIGHT = "video_height";

    private final Context context;
    private final SharedPreferences preferences;

    ReceiverSettings(Context context) {
        this.context = context.getApplicationContext();
        this.preferences = this.context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    String name() {
        return preferences.getString(KEY_NAME, defaultName());
    }

    /** Keep the AirPlay receiver name aligned with the launcher brand. */
    private static String defaultName() {
        return "MTGA LauncherTV";
    }

    void setName(String name) {
        preferences.edit().putString(KEY_NAME, name).apply();
    }

    boolean startOnBoot() {
        return preferences.getBoolean(KEY_START_ON_BOOT, true);
    }

    void setStartOnBoot(boolean enabled) {
        preferences.edit().putBoolean(KEY_START_ON_BOOT, enabled).apply();
    }

    /** The mirroring height senders are asked for: 720, 1080 (default) or 2160. */
    int videoHeight() {
        return preferences.getInt(KEY_VIDEO_HEIGHT, 1080);
    }

    void setVideoHeight(int height) {
        preferences.edit().putInt(KEY_VIDEO_HEIGHT, height).apply();
    }

    /** A random, locally administered unicast MAC-style identifier, created once. */
    byte[] deviceIdentifier() {
        return readBytes(KEY_DEVICE_IDENTIFIER, 6);
    }

    /** The Ed25519 seed behind the advertised public key, created once. */
    byte[] identitySeed() {
        return readBytes(KEY_IDENTITY_SEED, 32);
    }

    synchronized byte[] hapControllerPublicKey(byte[] identifier) {
        String encodedIdentifier = Base64.encodeToString(identifier, Base64.NO_WRAP);
        Set<String> controllers = preferences.getStringSet(KEY_HAP_CONTROLLERS, null);
        if (controllers != null) {
            String prefix = encodedIdentifier + ":";
            for (String controller : controllers) {
                if (controller.startsWith(prefix)) {
                    try {
                        return Base64.decode(controller.substring(prefix.length()), Base64.NO_WRAP);
                    } catch (IllegalArgumentException ignored) {
                        return null;
                    }
                }
            }
        }
        if (encodedIdentifier.equals(preferences.getString(KEY_HAP_CONTROLLER_IDENTIFIER, null))) {
            return optionalBytes(KEY_HAP_CONTROLLER_PUBLIC_KEY);
        }
        return null;
    }

    synchronized void saveHapController(byte[] identifier, byte[] publicKey) {
        String encodedIdentifier = Base64.encodeToString(identifier, Base64.NO_WRAP);
        String encodedPublicKey = Base64.encodeToString(publicKey, Base64.NO_WRAP);
        Set<String> controllers = new HashSet<String>();
        Set<String> existing = preferences.getStringSet(KEY_HAP_CONTROLLERS, null);
        if (existing != null) {
            controllers.addAll(existing);
        }
        String legacyIdentifier = preferences.getString(KEY_HAP_CONTROLLER_IDENTIFIER, null);
        String legacyPublicKey = preferences.getString(KEY_HAP_CONTROLLER_PUBLIC_KEY, null);
        if (legacyIdentifier != null && legacyPublicKey != null) {
            controllers.add(legacyIdentifier + ":" + legacyPublicKey);
        }
        String prefix = encodedIdentifier + ":";
        for (String controller : new HashSet<String>(controllers)) {
            if (controller.startsWith(prefix)) {
                controllers.remove(controller);
            }
        }
        controllers.add(prefix + encodedPublicKey);
        preferences.edit()
                .putStringSet(KEY_HAP_CONTROLLERS, controllers)
                .putString(KEY_HAP_CONTROLLER_IDENTIFIER, encodedIdentifier)
                .putString(KEY_HAP_CONTROLLER_PUBLIC_KEY, encodedPublicKey)
                .commit();
    }

    private byte[] readBytes(String key, int length) {
        String stored = preferences.getString(key, null);
        if (stored != null) {
            byte[] decoded = Base64.decode(stored, Base64.NO_WRAP);
            if (decoded.length == length) {
                return decoded;
            }
        }
        byte[] value = new byte[length];
        new SecureRandom().nextBytes(value);
        if (length == 6) {
            value[0] = (byte) ((value[0] & 0xFC) | 0x02);
        }
        preferences.edit().putString(key, Base64.encodeToString(value, Base64.NO_WRAP)).commit();
        return value;
    }

    private byte[] optionalBytes(String key) {
        String stored = preferences.getString(key, null);
        if (stored == null) {
            return null;
        }
        try {
            return Base64.decode(stored, Base64.NO_WRAP);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
