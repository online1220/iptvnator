package org.tvshell.iptvnator.backend.managed;

import org.tvshell.iptvnator.backend.Json;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Status part of the last good {@code GET /config} answer, with the device time it was received
 * at. Kept (encrypted) so the app can keep playing for the offline grace period. The playlists
 * live in {@link PlaylistBook}; a Phase 3 snapshot still carries them as {@link #legacyPlaylists}.
 */
public final class Snapshot {

    public final String status;          // trial | active | expired | blocked
    public final long trialEndsAtMs;     // 0 when unknown
    public final long expiresAtMs;       // 0 when none
    public final boolean lifetime;
    public final long serverTimeMs;      // server clock at the answer, 0 when unknown
    public final long syncedAtMs;        // device clock at the answer
    /** Playlists stored by Phase 3 builds, read once to seed the {@link PlaylistBook}; never written. */
    public final List<Object> legacyPlaylists;

    public Snapshot(String status, long trialEndsAtMs, long expiresAtMs, boolean lifetime,
                    long serverTimeMs, long syncedAtMs) {
        this(status, trialEndsAtMs, expiresAtMs, lifetime, serverTimeMs, syncedAtMs, null);
    }

    private Snapshot(String status, long trialEndsAtMs, long expiresAtMs, boolean lifetime,
                     long serverTimeMs, long syncedAtMs, List<Object> legacyPlaylists) {
        this.status = status == null ? "" : status;
        this.trialEndsAtMs = trialEndsAtMs;
        this.expiresAtMs = expiresAtMs;
        this.lifetime = lifetime;
        this.serverTimeMs = serverTimeMs;
        this.syncedAtMs = syncedAtMs;
        this.legacyPlaylists = legacyPlaylists == null ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(legacyPlaylists));
    }

    /** Server clock minus device clock at sync time; corrects a TV whose clock is wrong. */
    public long clockSkewMs() {
        return serverTimeMs > 0 ? serverTimeMs - syncedAtMs : 0;
    }

    /** Server clock estimate for a device time: what {@code client_changed_at} carries. */
    public long serverTime(long deviceMs) {
        return deviceMs + clockSkewMs();
    }

    /** True for trial and active: the website list may then replace the TV's copy. */
    public boolean playable() {
        return "trial".equals(status) || "active".equals(status);
    }

    /** From a parsed /config body (the playlists are merged separately). */
    public static Snapshot fromConfig(Map<String, Object> body, long nowMs) {
        return new Snapshot(
            str(body.get("status")),
            iso(str(body.get("trial_ends_at"))),
            iso(str(body.get("expires_at"))),
            Boolean.TRUE.equals(body.get("lifetime")),
            iso(str(body.get("server_time"))),
            nowMs);
    }

    public String toJson() {
        Map<String, Object> out = Json.object();
        out.put("status", status);
        out.put("trialEndsAtMs", trialEndsAtMs);
        out.put("expiresAtMs", expiresAtMs);
        out.put("lifetime", lifetime);
        out.put("serverTimeMs", serverTimeMs);
        out.put("syncedAtMs", syncedAtMs);
        return Json.write(out);
    }

    /** Null when the text is not a stored snapshot. */
    @SuppressWarnings("unchecked")
    public static Snapshot fromJson(String text) {
        if (text == null) return null;
        try {
            Object parsed = Json.parse(text);
            if (!(parsed instanceof Map)) return null;
            Map<String, Object> m = (Map<String, Object>) parsed;
            Object list = m.get("playlists");
            return new Snapshot(str(m.get("status")), num(m.get("trialEndsAtMs")), num(m.get("expiresAtMs")),
                Boolean.TRUE.equals(m.get("lifetime")), num(m.get("serverTimeMs")), num(m.get("syncedAtMs")),
                list instanceof List ? (List<Object>) list : null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** ISO 8601 UTC as the plugin sends it ({@code 2026-12-03T16:22:28Z}); 0 when absent or malformed. */
    static long iso(String value) {
        if (value == null || value.isEmpty()) return 0;
        // java.time needs API 26; minSdk is 25.
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        format.setLenient(false);
        try {
            return format.parse(value).getTime();
        } catch (ParseException e) {
            return 0;
        }
    }

    private static String str(Object value) {
        return value instanceof String ? (String) value : null;
    }

    private static long num(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0;
    }
}
