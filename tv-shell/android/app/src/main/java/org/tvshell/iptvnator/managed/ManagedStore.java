package org.tvshell.iptvnator.managed;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.tvshell.iptvnator.backend.managed.ManagedSync;
import org.tvshell.iptvnator.backend.managed.Snapshot;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * App-private storage for the plugin credentials, the last good status and the TV's playlists.
 * The token, the device key (kept so Settings can always show it) and the playlists (they carry
 * provider passwords) are encrypted with a non-exportable Android Keystore key; Android backups
 * are off for the whole app ({@code allowBackup="false"}). Nothing here is ever logged.
 */
final class ManagedStore implements ManagedSync.Storage {

    private static final String PREFS = "tvpm-device";
    private static final String ALIAS = "tvpm-device-v1";
    private static final String TOKEN = "token";
    private static final String KEY = "deviceKey";
    private static final String SNAPSHOT = "snapshot";
    private static final String PLAYLISTS = "playlists";
    private static final String NEEDS_KEY = "needsKey";
    private static final String FALLBACK_SEED = "fallbackSeed";
    private static final String WELCOMED = "welcomed";

    private final SharedPreferences prefs;

    ManagedStore(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @Override public synchronized String token() { return read(TOKEN); }

    @Override public synchronized String deviceKey() { return read(KEY); }

    @Override
    public synchronized void saveCredentials(String token, String deviceKey) {
        SharedPreferences.Editor edit = prefs.edit();
        put(edit, TOKEN, token);
        put(edit, KEY, deviceKey);
        edit.commit();
    }

    @Override public synchronized void clearToken() { prefs.edit().remove(TOKEN).commit(); }

    @Override public synchronized Snapshot snapshot() { return Snapshot.fromJson(read(SNAPSHOT)); }

    @Override
    public synchronized void saveSnapshot(Snapshot snapshot) {
        SharedPreferences.Editor edit = prefs.edit();
        put(edit, SNAPSHOT, snapshot.toJson());
        edit.commit();
    }

    /** The TV's playlists and queued changes ({@code PlaylistBook}); provider passwords inside, so encrypted. */
    @Override public synchronized String playlists() { return read(PLAYLISTS); }

    @Override
    public synchronized void savePlaylists(String json) {
        SharedPreferences.Editor edit = prefs.edit();
        put(edit, PLAYLISTS, json);
        edit.commit();
    }

    @Override public synchronized boolean needsKey() { return prefs.getBoolean(NEEDS_KEY, false); }

    @Override public synchronized void setNeedsKey(boolean needsKey) { prefs.edit().putBoolean(NEEDS_KEY, needsKey).commit(); }

    /** Random seed for the device ID when the Android ID is unusable; created once. */
    synchronized String fallbackSeed() {
        String seed = prefs.getString(FALLBACK_SEED, null);
        if (seed == null) {
            seed = UUID.randomUUID().toString();
            prefs.edit().putString(FALLBACK_SEED, seed).commit();
        }
        return seed;
    }

    /** True once the customer saw the Activation screen with their MAC and key. */
    synchronized boolean welcomed() { return prefs.getBoolean(WELCOMED, false); }

    synchronized void setWelcomed() { prefs.edit().putBoolean(WELCOMED, true).apply(); }

    private void put(SharedPreferences.Editor edit, String name, String value) {
        if (value == null) {
            edit.remove(name);
            return;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
            byte[] data = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            edit.putString(name, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":"
                + Base64.encodeToString(data, Base64.NO_WRAP));
        } catch (Exception e) {
            // Keystore unavailable: store nothing rather than plain text. The next sync registers again.
            edit.remove(name);
        }
    }

    private String read(String name) {
        String stored;
        try { stored = prefs.getString(name, null); } catch (ClassCastException e) { return null; }
        if (stored == null) return null;
        int colon = stored.indexOf(':');
        if (colon <= 0) return null;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(stored.substring(0, colon), Base64.NO_WRAP)));
            cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(Base64.decode(stored.substring(colon + 1), Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey) store.getKey(ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
