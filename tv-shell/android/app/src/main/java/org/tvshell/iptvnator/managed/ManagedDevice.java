package org.tvshell.iptvnator.managed;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import org.tvshell.iptvnator.BuildConfig;
import org.tvshell.iptvnator.ShellApp;
import org.tvshell.iptvnator.backend.Json;
import org.tvshell.iptvnator.backend.managed.DeviceId;
import org.tvshell.iptvnator.backend.managed.DeviceState;
import org.tvshell.iptvnator.backend.managed.ManagedSync;
import org.tvshell.iptvnator.backend.managed.PluginClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Managed mode: the TV registers with the TV Player Manager site and syncs its playlists both
 * ways. Owns the device ID, the plugin calls and the stored playlists; the web app only receives
 * the playlist list and sends its own changes back. The token and the device key stay here.
 */
public final class ManagedDevice {

    /** How often a running app syncs again (plus at every launch, on resume when due and on Refresh). */
    public static final long SYNC_INTERVAL_MS = 4L * 60 * 60 * 1000;

    public interface Callback {
        void done(ManagedSync.Result result);
    }

    /** Null when stored; otherwise the refusal code for the web app. */
    public interface SaveCallback {
        void done(String problem);
    }

    private static ManagedDevice instance;

    private final ManagedStore store;
    private final ManagedSync sync;
    private final String mac;
    private final String appVersion;
    /** Network calls, one at a time. */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "tvpm-sync"));
    /** Local saves: never wait for the network, so they work offline and feel instant. */
    private final ExecutorService local = Executors.newSingleThreadExecutor(r -> new Thread(r, "tvpm-local"));
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Callback> waiting = new ArrayList<>();
    private boolean syncQueued;
    private volatile long lastAttemptAt;
    /** The Activation screen was passed in this process (trial: once per app launch). */
    private volatile boolean continued;

    public static synchronized ManagedDevice get(Context context) {
        if (instance == null) instance = new ManagedDevice(context.getApplicationContext());
        return instance;
    }

    private ManagedDevice(Context context) {
        store = new ManagedStore(context);
        appVersion = versionName(context);
        sync = new ManagedSync(new PluginClient(BuildConfig.TVPM_SERVER_URL, "TvPlayer/" + appVersion), store);
        mac = deviceId(context, store);
    }

    @SuppressLint("HardwareIds") // a hash of it, see DeviceId
    private static String deviceId(Context context, ManagedStore store) {
        String androidId = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
        return DeviceId.fromSeed(DeviceId.usable(androidId) ? androidId : "random:" + store.fallbackSeed());
    }

    private static String versionName(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return "0";
        }
    }

    public String mac() { return mac; }

    /** The site the customer can also manage playlists on (shown on the Activation screen). */
    public static String website() { return BuildConfig.TVPM_SERVER_URL; }

    /** Shown next to the MAC, read from Keystore-encrypted storage. Null until registration succeeded. */
    public String deviceKey() { return store.deviceKey(); }

    /** Decision from storage, without network (app start). */
    public DeviceState.Decision cached() { return sync.cached(System.currentTimeMillis()); }

    /**
     * Status and days left for Settings, from the last status the server sent, also when offline
     * for longer than the grace period. OFFLINE with an empty status: never synced.
     */
    public DeviceState.Decision summary() {
        return DeviceState.decide(store.snapshot(), true, System.currentTimeMillis());
    }

    public boolean welcomed() { return store.welcomed(); }

    public void setWelcomed() { store.setWelcomed(); }

    /** True once the user pressed Continue on the Activation screen since the app started. */
    public boolean continued() { return continued; }

    public void setContinued() { continued = true; }

    /** A trial shows the Activation screen at every launch; a paid device only the first time. */
    public boolean mustShowActivation(DeviceState.Decision decision) {
        if (decision.screen != DeviceState.Screen.PLAY || !welcomed()) return true;
        return "trial".equals(decision.status) && !continued;
    }

    public boolean syncDue() { return System.currentTimeMillis() - lastAttemptAt >= SYNC_INTERVAL_MS; }

    /**
     * What the web app receives: the TV's playlists and the refusals of the last sync. Null when
     * the device must not play (the playlists stay stored, hidden).
     */
    public String webPayload(List<ManagedSync.Notice> notices) {
        if (cached().screen != DeviceState.Screen.PLAY) return null;
        Map<String, Object> out = Json.object();
        out.put("playlists", sync.pageList());
        if (notices != null && !notices.isEmpty()) {
            List<Object> list = new ArrayList<>();
            for (ManagedSync.Notice n : notices) {
                Map<String, Object> item = Json.object();
                item.put("code", n.code);
                item.put("name", n.name);
                list.add(item);
            }
            out.put("notices", list);
        }
        return Json.write(out);
    }

    /** An add or edit from the web app (JSON object); stored at once and queued for the website. */
    public void save(String json, SaveCallback callback) {
        local.execute(() -> {
            String problem;
            try {
                Object parsed = Json.parse(json);
                problem = parsed instanceof Map ? sync.save((Map<?, ?>) parsed, System.currentTimeMillis()) : "invalid";
            } catch (RuntimeException e) {
                problem = "invalid";
            }
            Log.i(ShellApp.TAG, "managed save: " + (problem == null ? "queued" : problem)); // no playlist data
            String answer = problem;
            main.post(() -> callback.done(answer));
        });
    }

    /** A delete from the web app; unknown IDs (rows that never synced) are fine. */
    public void delete(String pageId, SaveCallback callback) {
        local.execute(() -> {
            sync.delete(pageId, System.currentTimeMillis());
            main.post(() -> callback.done(null));
        });
    }

    /**
     * Sends queued changes and fetches the config. Calls that arrive while one is waiting to start
     * share it, so a burst of edits costs one round trip.
     */
    public void sync(Callback callback) {
        lastAttemptAt = System.currentTimeMillis();
        synchronized (waiting) {
            waiting.add(callback);
            if (syncQueued) return;
            syncQueued = true;
        }
        worker.execute(() -> {
            List<Callback> batch;
            synchronized (waiting) {
                syncQueued = false;
                batch = new ArrayList<>(waiting);
                waiting.clear();
            }
            ManagedSync.Result result = sync.sync(mac, appVersion, System.currentTimeMillis());
            // Status and counts only, never credentials or playlist contents.
            Log.i(ShellApp.TAG, "managed sync: " + result.decision + " pending=" + sync.book().pendingCount());
            main.post(() -> {
                for (Callback c : batch) c.done(result);
            });
        });
    }

    public void submitKey(String typedKey, Callback callback) {
        lastAttemptAt = System.currentTimeMillis();
        worker.execute(() -> {
            ManagedSync.Result result = sync.submitKey(mac, appVersion, typedKey, System.currentTimeMillis());
            Log.i(ShellApp.TAG, "managed key check: " + result.keyProblem + " " + result.decision);
            main.post(() -> callback.done(result));
        });
    }
}
