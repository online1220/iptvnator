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
import org.tvshell.iptvnator.backend.managed.DeviceId;
import org.tvshell.iptvnator.backend.managed.DeviceState;
import org.tvshell.iptvnator.backend.managed.ManagedSync;
import org.tvshell.iptvnator.backend.managed.PluginClient;
import org.tvshell.iptvnator.backend.managed.Snapshot;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Managed mode: this build's playlists come only from the TV Player Manager site. Owns the device
 * ID, the plugin calls and the stored config; the web app only receives the playlists.
 */
public final class ManagedDevice {

    /** How often a running app syncs again (plus at every launch and on Refresh). */
    public static final long SYNC_INTERVAL_MS = 4L * 60 * 60 * 1000;

    public interface Callback {
        void done(ManagedSync.Result result);
    }

    private static ManagedDevice instance;

    private final Context context;
    private final ManagedStore store;
    private final ManagedSync sync;
    private final String mac;
    private final String appVersion;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "tvpm-sync"));
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile long lastAttemptAt;

    public static synchronized ManagedDevice get(Context context) {
        if (instance == null) instance = new ManagedDevice(context.getApplicationContext());
        return instance;
    }

    private ManagedDevice(Context context) {
        this.context = context;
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

    /** The site the customer manages playlists on (shown on the Activation screen). */
    public static String website() { return BuildConfig.TVPM_SERVER_URL; }

    /** Shown next to the MAC. Null until registration succeeded. */
    public String deviceKey() { return store.deviceKey(); }

    /** Decision from storage, without network (app start). */
    public DeviceState.Decision cached() { return sync.cached(System.currentTimeMillis()); }

    public boolean welcomed() { return store.welcomed(); }

    public void setWelcomed() { store.setWelcomed(); }

    public boolean syncDue() { return System.currentTimeMillis() - lastAttemptAt >= SYNC_INTERVAL_MS; }

    /** Playlists for the web app, or null when the device must not play. */
    public String webPayload() {
        DeviceState.Decision decision = cached();
        if (decision.screen != DeviceState.Screen.PLAY) return null;
        Snapshot snapshot = store.snapshot();
        return snapshot == null ? null : snapshot.webPayload();
    }

    public void sync(Callback callback) {
        lastAttemptAt = System.currentTimeMillis();
        worker.execute(() -> {
            ManagedSync.Result result = sync.sync(mac, appVersion, System.currentTimeMillis());
            Log.i(ShellApp.TAG, "managed sync: " + result.decision); // status only, never credentials
            main.post(() -> callback.done(result));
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
