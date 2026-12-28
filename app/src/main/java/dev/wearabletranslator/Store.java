package dev.wearabletranslator;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/** Settings. The service keys are encrypted with a key that never leaves this phone. */
final class Store {
    static final List<String> KEYS = List.of("soniox", "claude", "openai");
    private static final String ALIAS = "service-keys";
    private static final int IV_BYTES = 12;
    private final SharedPreferences prefs;

    Store(Context context) {
        prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    Config config() {
        return new Config(prefs.getString("me", "sk"), prefs.getString("others", "lt"),
                prefs.getString("service", "soniox"), prefs.getString("myVoice", "Adrian"),
                prefs.getString("theirVoice", "Adrian"), prefs.getBoolean("speakerForMe", true),
                key("soniox"), key("claude"), key("openai"));
    }

    void save(JSONObject changes) {
        SharedPreferences.Editor edit = prefs.edit();
        for (String name : List.of("me", "others", "myVoice", "theirVoice")) {
            String value = changes.optString(name);
            if (!value.isEmpty()) edit.putString(name, value);
        }
        if (Config.SERVICES.contains(changes.optString("service"))) {
            edit.putString("service", changes.optString("service"));
        }
        if (changes.has("speakerForMe")) edit.putBoolean("speakerForMe", changes.optBoolean("speakerForMe"));
        if (changes.has("lendKey")) edit.putBoolean("lendKey", changes.optBoolean("lendKey"));
        if (changes.has("name")) edit.putString("name", changes.optString("name").trim());
        edit.apply();
    }

    /** What the other phones call you. May be empty. */
    String name() {
        return prefs.getString("name", "");
    }

    /** Whether phones without a key may use this phone's Soniox account. */
    boolean lendKey() {
        return prefs.getBoolean("lendKey", false);
    }

    String catalog() {
        return prefs.getString("catalog", "{}");
    }

    void catalog(String json) {
        prefs.edit().putString("catalog", json).apply();
    }

    /** An empty value removes the key. */
    void saveKey(String name, String value) throws GeneralSecurityException {
        if (!KEYS.contains(name)) return;
        if (value.isEmpty()) {
            prefs.edit().remove("key-" + name).apply();
            return;
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, secret());
        byte[] secret = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
        byte[] all = Arrays.copyOf(cipher.getIV(), IV_BYTES + secret.length);
        System.arraycopy(secret, 0, all, IV_BYTES, secret.length);
        prefs.edit().putString("key-" + name, Base64.encodeToString(all, Base64.NO_WRAP)).apply();
    }

    String key(String name) {
        String saved = prefs.getString("key-" + name, "");
        if (saved.isEmpty()) return "";
        try {
            byte[] all = Base64.decode(saved, Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, secret(), new GCMParameterSpec(128, all, 0, IV_BYTES));
            return new String(cipher.doFinal(all, IV_BYTES, all.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return "";  // unreadable, so it has to be entered again
        }
    }

    private static SecretKey secret() throws GeneralSecurityException {
        try {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            if (store.getKey(ALIAS, null) instanceof SecretKey existing) return existing;
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException(e);
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
