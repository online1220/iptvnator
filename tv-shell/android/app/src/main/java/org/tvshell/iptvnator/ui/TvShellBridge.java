package org.tvshell.iptvnator.ui;

import android.util.Log;

import org.tvshell.iptvnator.ShellApp;
import org.tvshell.iptvnator.backend.Json;

import java.util.List;

/** Dispatches messages from the trusted main frame on the UI thread. */
final class TvShellBridge {
    private final MainActivity activity;

    TvShellBridge(MainActivity activity) {
        this.activity = activity;
    }

    void receive(String message) {
        if (message == null || message.length() > 64 * 1024) return;
        Object parsed;
        try {
            parsed = Json.parse(message);
        } catch (Json.JsonException | NumberFormatException ignored) {
            return;
        }
        if (!(parsed instanceof List<?>)) return;
        List<?> args = (List<?>) parsed;
        String command = stringAt(args, 0);
        if (command == null) return;
        switch (command) {
            case "onReady":
                Log.i(ShellApp.TAG, "web app ready");
                activity.onWebAppReady();
                break;
            case "playNative":
                if (args.size() == 3) {
                    String id = stringAt(args, 1);
                    if (id != null && id.matches("[a-f0-9-]{36}")) activity.playNative(id, args.get(2));
                }
                break;
            case "acknowledgeNativePlaybackCheckpoint":
                String checkpointId = stringAt(args, 1);
                if (checkpointId != null) activity.acknowledgeNativePlaybackCheckpoint(checkpointId);
                break;
            case "stopNative":
                String playbackId = stringAt(args, 1);
                if (playbackId != null) activity.stopNative(playbackId);
                break;
            case "openExternal":
            case "onUrlCopied":
            case "onPlaybackError":
                String url = stringAt(args, 1);
                String title = stringAt(args, 2);
                if (url == null || title == null) return;
                if (command.equals("openExternal")) activity.openExternal(url, title);
                else activity.offerExternal(url, title, command.equals("onPlaybackError"));
                break;
            case "setKeepScreenOn":
                if (args.size() > 1 && args.get(1) instanceof Boolean) {
                    activity.setKeepScreenOn((Boolean) args.get(1));
                }
                break;
            case "exitApp":
                activity.finishAffinity();
                break;
            case "showExitHint":
                activity.showExitHint();
                break;
            case "toast":
                String text = stringAt(args, 1);
                if (text != null) activity.toast(text);
                break;
            case "showKeyboard":
                activity.showKeyboard();
                break;
            case "openSettings":
                if (args.size() == 1) activity.openSettings();
                else if (args.size() == 2) activity.openSettingsSection(stringAt(args, 1));
                break;
            case "scanLibraryQr":
                if (args.size() == 1) activity.scanLibraryQr();
                break;
            case "inviteAccessDevice":
                if (args.size() == 1) activity.inviteAccessDevice();
                break;
            case "disconnectLibrary":
                if (args.size() == 1) activity.disconnectLibrary();
                break;
            case "removeLibraryPairing":
                if (args.size() == 1) activity.removeLibraryPairing();
                break;
            case "pairLibrary":
                if (args.size() == 3) activity.pairLibrary(stringAt(args, 1), stringAt(args, 2));
                break;
            case "connectNasLibrary":
                if (args.size() == 3 && args.get(2) instanceof Boolean)
                    activity.connectNasLibrary(stringAt(args, 1), (Boolean) args.get(2));
                break;
            case "connectLibrary":
                if (args.size() == 2) activity.connectLibrary(stringAt(args, 1));
                break;
            // Managed mode. The page asks for the TV's playlists, or a fresh sync (Refresh); the
            // answer is a CustomEvent with the playlists only. The page's own adds, edits and
            // deletes are stored natively and synced with the website. The app token and the
            // device key never reach the page.
            case "managedReady":
                if (args.size() == 1) activity.pushManagedConfig();
                break;
            case "syncManaged":
                if (args.size() == 1) activity.syncManaged();
                break;
            case "managedSave": {
                String requestId = stringAt(args, 1);
                String change = stringAt(args, 2);
                if (args.size() == 3 && validRequestId(requestId) && change != null) {
                    activity.saveManagedPlaylist(requestId, change);
                }
                break;
            }
            case "managedDelete": {
                String requestId = stringAt(args, 1);
                String pageId = stringAt(args, 2);
                if (args.size() == 3 && validRequestId(requestId) && pageId != null
                    && pageId.matches("[A-Za-z0-9._:-]{1,100}")) {
                    activity.deleteManagedPlaylist(requestId, pageId);
                }
                break;
            }
            case "openActivation":
                if (args.size() == 1) activity.openActivation();
                break;
        }
    }

    private static boolean validRequestId(String id) {
        return id != null && id.matches("[A-Za-z0-9-]{1,64}");
    }

    private static String stringAt(List<?> args, int index) {
        return index < args.size() && args.get(index) instanceof String ? (String) args.get(index) : null;
    }
}
