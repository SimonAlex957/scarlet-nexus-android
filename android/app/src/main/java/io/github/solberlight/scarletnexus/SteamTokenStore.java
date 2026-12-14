package io.github.solberlight.scarletnexus;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.GCMParameterSpec;

/** Stores the Steam refresh token encrypted with a key that never leaves Android Keystore. */
final class SteamTokenStore {
    private static final String PREFS = "steam_session";
    private static final String VALUE = "encrypted_credentials";
    private static final String KEY_ALIAS = "scarlet_nexus_steam_refresh";

    static final class Credentials {
        final String account;
        final String refreshToken;
        Credentials(String account, String refreshToken) {
            this.account = account;
            this.refreshToken = refreshToken;
        }
    }

    private SteamTokenStore() {}

    static void save(Context context, String account, String refreshToken) throws Exception {
        if (account == null || account.trim().isEmpty() || refreshToken == null || refreshToken.isEmpty())
            throw new IllegalArgumentException("Steam account session is incomplete.");
        byte[] plain = (account + "\n" + refreshToken).getBytes(StandardCharsets.UTF_8);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = cipher.getIV();
        byte[] encrypted = cipher.doFinal(plain);
        ByteBuffer payload = ByteBuffer.allocate(iv.length + encrypted.length);
        payload.put(iv).put(encrypted);
        if (!prefs(context).edit().putString(VALUE, Base64.encodeToString(payload.array(), Base64.NO_WRAP)).commit()) {
            throw new IllegalStateException("Could not save the encrypted Steam session.");
        }
    }

    static Credentials load(Context context) throws Exception {
        String encoded = prefs(context).getString(VALUE, null);
        if (encoded == null) return null;
        try {
            byte[] payload = Base64.decode(encoded, Base64.NO_WRAP);
            if (payload.length <= 12) throw new IllegalStateException("Stored Steam session is invalid.");
            byte[] iv = new byte[12];
            byte[] encrypted = new byte[payload.length - iv.length];
            ByteBuffer.wrap(payload).get(iv).get(encrypted);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            String plain = new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
            int separator = plain.indexOf('\n');
            if (separator <= 0 || separator == plain.length() - 1)
                throw new IllegalStateException("Stored Steam session is invalid.");
            return new Credentials(plain.substring(0, separator), plain.substring(separator + 1));
        } catch (Exception e) {
            clear(context);
            try {
                deleteKey();
            } catch (Exception cleanupError) {
                e.addSuppressed(cleanupError);
            }
            throw new IllegalStateException("Saved Steam session could not be decrypted; sign in again.", e);
        }
    }

    static void clear(Context context) {
        prefs(context).edit().remove(VALUE).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static Key key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        Key existing = store.getKey(KEY_ALIAS, null);
        if (existing != null) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }

    private static void deleteKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        store.deleteEntry(KEY_ALIAS);
    }
}
