package org.tvshell.iptvnator.backend.managed;

import org.tvshell.iptvnator.backend.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * HTTP calls to the TV Player Manager plugin ({@code /wp-json/tvplayer/v1}). Pure Java so the
 * request and answer handling is tested on the JVM. Never logs tokens, keys or bodies.
 */
public final class PluginClient implements ManagedSync.Api {

    private static final int TIMEOUT_MS = 15_000;
    private static final int MAX_BODY = 2 * 1024 * 1024;

    private final String apiBase;
    private final String userAgent;

    /** @param serverUrl site root, e.g. {@code https://tv.example.com} (a trailing slash is fine) */
    public PluginClient(String serverUrl, String userAgent) {
        String root = serverUrl == null ? "" : serverUrl.trim();
        while (root.endsWith("/")) root = root.substring(0, root.length() - 1);
        this.apiBase = root + "/wp-json/tvplayer/v1";
        this.userAgent = userAgent;
    }

    String apiBase() {
        return apiBase;
    }

    @Override
    public ManagedSync.Reply register(String mac, String appVersion, String deviceKey) throws IOException {
        Map<String, Object> body = Json.object();
        body.put("mac", mac);
        if (appVersion != null && !appVersion.isEmpty()) body.put("app_version", appVersion);
        if (deviceKey != null) body.put("device_key", deviceKey);
        return send("POST", "/register", null, Json.write(body));
    }

    @Override
    public ManagedSync.Reply config(String token, String appVersion) throws IOException {
        String query = appVersion == null || appVersion.isEmpty() ? "" : "?app_version=" + java.net.URLEncoder.encode(appVersion, "UTF-8");
        return send("GET", "/config" + query, token, null);
    }

    @Override
    public ManagedSync.Reply createPlaylist(String token, Map<String, Object> body) throws IOException {
        return send("POST", "/playlists", token, Json.write(body));
    }

    @Override
    public ManagedSync.Reply updatePlaylist(String token, long id, Map<String, Object> body) throws IOException {
        return send("PUT", "/playlists/" + id, token, Json.write(body));
    }

    /**
     * {@code client_changed_at} goes in the query string: Android's HttpURLConnection refuses a
     * body on DELETE, and WordPress reads either.
     */
    @Override
    public ManagedSync.Reply deletePlaylist(String token, long id, long clientChangedAtMs) throws IOException {
        return send("DELETE", "/playlists/" + id + "?client_changed_at=" + clientChangedAtMs, token, null);
    }

    @SuppressWarnings("unchecked")
    private ManagedSync.Reply send(String method, String path, String token, String json) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(apiBase + path).openConnection();
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false); // a redirect could move the token to another host
            connection.setRequestProperty("Accept", "application/json");
            if (userAgent != null) connection.setRequestProperty("User-Agent", userAgent);
            if (token != null) {
                connection.setRequestProperty("Authorization", "Bearer " + token);
                connection.setRequestProperty("X-TVPlayer-Token", token); // hosts that strip Authorization
            }
            if (json != null) {
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String text = stream == null ? "" : read(stream);
            Map<String, Object> body = null;
            if (!text.isEmpty()) {
                try {
                    Object parsed = Json.parse(text);
                    if (parsed instanceof Map) body = (Map<String, Object>) parsed;
                } catch (RuntimeException notJson) {
                    // An HTML error page from a proxy: status only.
                }
            }
            if (status >= 500 || ((status == 200 || status == 201) && body == null)) throw new IOException("server error " + status);
            return new ManagedSync.Reply(status, body);
        } finally {
            connection.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream input = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = input.read(buffer)) != -1) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_BODY) throw new IOException("answer too large");
            }
            return out.toString("UTF-8");
        }
    }
}
