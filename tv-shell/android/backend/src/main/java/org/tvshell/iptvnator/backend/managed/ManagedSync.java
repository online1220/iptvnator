package org.tvshell.iptvnator.backend.managed;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Registration and two-way playlist sync with the TV Player Manager plugin.
 *
 * <ul>
 *   <li>First launch: {@code POST /register} creates the device; the token and the 6-digit key are stored.</li>
 *   <li>Reinstall (app data gone, MAC already registered): the plugin answers 409 and the user types
 *       the device key; no new device is created. A 401 later re-registers once with the stored key.</li>
 *   <li>Every sync first sends the TV's own changes (the outbox in {@link PlaylistBook}), then pulls
 *       {@code GET /config} and merges it, deletions included. Latest change wins on the server:
 *       each change carries the time it was made on the TV, corrected to server time.</li>
 *   <li>No answer (network, 5xx, 429): changes stay queued and the last good config is used within
 *       the offline grace period. Expired and blocked devices keep their playlists, hidden.</li>
 * </ul>
 *
 * Tokens and keys are never logged or put into messages.
 */
public final class ManagedSync {

    /** One HTTP answer from the plugin. */
    public static final class Reply {
        public final int status;
        public final Map<String, Object> body;

        public Reply(int status, Map<String, Object> body) {
            this.status = status;
            this.body = body == null ? Collections.<String, Object>emptyMap() : body;
        }

        String code() {
            Object code = body.get("code");
            return code instanceof String ? (String) code : "";
        }

        String string(String key) {
            Object value = body.get(key);
            return value instanceof String ? (String) value : null;
        }

        /** The playlist of a write answer, also inside a 409 ({@code data.playlist}). */
        Map<?, ?> playlist() {
            Object p = body.get("playlist");
            if (p instanceof Map) return (Map<?, ?>) p;
            Object data = body.get("data");
            p = data instanceof Map ? ((Map<?, ?>) data).get("playlist") : null;
            return p instanceof Map ? (Map<?, ?>) p : Collections.emptyMap();
        }
    }

    public interface Api {
        Reply register(String mac, String appVersion, String deviceKey) throws IOException;

        Reply config(String token, String appVersion) throws IOException;

        Reply createPlaylist(String token, Map<String, Object> body) throws IOException;

        Reply updatePlaylist(String token, long id, Map<String, Object> body) throws IOException;

        Reply deletePlaylist(String token, long id, long clientChangedAtMs) throws IOException;
    }

    /** Credentials and playlists must be kept in encrypted storage by the implementation. */
    public interface Storage {
        String token();

        String deviceKey();

        void saveCredentials(String token, String deviceKey);

        void clearToken();

        Snapshot snapshot();

        void saveSnapshot(Snapshot snapshot);

        boolean needsKey();

        void setNeedsKey(boolean needsKey);

        /** The stored {@link PlaylistBook}, or null before the first save. */
        String playlists();

        void savePlaylists(String json);
    }

    /** Why the device-key form shows a message. */
    public enum KeyProblem { NONE, WRONG_KEY, LOCKED, INVALID_FORMAT, NO_CONNECTION }

    /** A TV change the website refused for good: {@code limit} or {@code invalid}. */
    public static final class Notice {
        public final String code;
        public final String name;

        Notice(String code, String name) {
            this.code = code;
            this.name = name;
        }
    }

    public static final class Result {
        public final DeviceState.Decision decision;
        public final KeyProblem keyProblem;
        /** Seconds to wait when the plugin locked the MAC (429), else 0. */
        public final long retryAfterSeconds;
        /** Refused TV changes to tell the user about; already removed or reverted locally. */
        public final List<Notice> notices;

        Result(DeviceState.Decision decision, KeyProblem keyProblem, long retryAfterSeconds) {
            this(decision, keyProblem, retryAfterSeconds, Collections.<Notice>emptyList());
        }

        Result(DeviceState.Decision decision, KeyProblem keyProblem, long retryAfterSeconds, List<Notice> notices) {
            this.decision = decision;
            this.keyProblem = keyProblem;
            this.retryAfterSeconds = retryAfterSeconds;
            this.notices = Collections.unmodifiableList(new ArrayList<>(notices));
        }

        Result with(List<Notice> more) {
            if (more.isEmpty()) return this;
            List<Notice> all = new ArrayList<>(notices);
            all.addAll(more);
            return new Result(decision, keyProblem, retryAfterSeconds, all);
        }
    }

    private enum Flush { DONE, STOPPED, AUTH }

    private final Api api;
    private final Storage storage;
    private PlaylistBook book;

    public ManagedSync(Api api, Storage storage) {
        this.api = api;
        this.storage = storage;
    }

    /** Decision from storage only, before any network call (app start). */
    public DeviceState.Decision cached(long nowMs) {
        if (storage.token() == null && storage.needsKey()) return DeviceState.enterKey();
        return DeviceState.decide(storage.snapshot(), false, nowMs);
    }

    // ------------------------------------------------------------------ the TV's own changes

    /** The local playlist list (loaded once; Phase 3 snapshots seed it). */
    public synchronized PlaylistBook book() {
        if (book == null) {
            String json = storage.playlists();
            book = PlaylistBook.fromJson(json);
            Snapshot last = storage.snapshot();
            if (json == null && last != null && !last.legacyPlaylists.isEmpty()) {
                book.mergeServer(last.legacyPlaylists);
                persist();
            }
        }
        return book;
    }

    /** A web app add or edit, queued for the website. Null when stored, else the refusal code. */
    public String save(Map<?, ?> change, long nowMs) {
        PlaylistBook b = book();
        String problem = b.save(change, changedAt(nowMs));
        if (problem == null) persist();
        return problem;
    }

    /** A web app delete, queued for the website. */
    public boolean delete(String pageId, long nowMs) {
        PlaylistBook b = book();
        boolean known = b.delete(pageId, changedAt(nowMs));
        if (known) persist();
        return known;
    }

    /** The playlists the web app shows (provider secrets included; never the token or the key). */
    public List<Object> pageList() {
        return book().pageList();
    }

    private long changedAt(long nowMs) {
        Snapshot last = storage.snapshot();
        return last == null ? nowMs : last.serverTime(nowMs);
    }

    private void persist() {
        PlaylistBook b = book();
        synchronized (b) {
            storage.savePlaylists(b.toJson());
        }
    }

    // ------------------------------------------------------------------ sync

    /** Registers when needed, sends queued changes, then fetches and merges the config. */
    public Result sync(String mac, String appVersion, long nowMs) {
        if (storage.token() == null) {
            if (storage.needsKey() && storage.deviceKey() == null) return new Result(DeviceState.enterKey(), KeyProblem.NONE, 0);
            Result registered = register(mac, appVersion, storage.deviceKey(), nowMs);
            if (registered != null) return registered;
        }
        List<Notice> notices = new ArrayList<>();
        Flush flushed = flush(notices);
        Result result = fetchConfig(mac, appVersion, nowMs, true);
        if (flushed == Flush.AUTH && storage.token() != null && result.decision.screen == DeviceState.Screen.PLAY) {
            // The token was replaced and fetchConfig registered again: send what is still queued.
            if (flush(notices) == Flush.DONE) result = fetchConfig(mac, appVersion, nowMs, false);
        }
        return result.with(notices);
    }

    /** The user typed the device key after a reinstall. */
    public Result submitKey(String mac, String appVersion, String typedKey, long nowMs) {
        String key = typedKey == null ? "" : typedKey.replaceAll("\\s+", "");
        if (!key.matches("\\d{6}")) return new Result(DeviceState.enterKey(), KeyProblem.INVALID_FORMAT, 0);
        storage.clearToken();
        Result registered = register(mac, appVersion, key, nowMs);
        if (registered != null) return registered;
        return fetchConfig(mac, appVersion, nowMs, false);
    }

    /** Null when a token is now stored; otherwise the result to show. */
    private Result register(String mac, String appVersion, String key, long nowMs) {
        Reply reply;
        try {
            reply = api.register(mac, appVersion, key);
        } catch (IOException e) {
            if (storage.needsKey()) return new Result(DeviceState.enterKey(), KeyProblem.NO_CONNECTION, 0);
            return new Result(DeviceState.decide(storage.snapshot(), false, nowMs), KeyProblem.NONE, 0);
        }
        String token = reply.string("token");
        String newKey = reply.string("device_key");
        if (newKey == null && reply.status == 200) newKey = key; // re-register answers with the typed key
        if ((reply.status == 200 || reply.status == 201) && token != null && token.matches("[0-9a-f]{64}")
            && newKey != null && newKey.matches("\\d{6}")) {
            storage.saveCredentials(token, newKey);
            storage.setNeedsKey(false);
            return null;
        }
        if (reply.status == 409 || "tvpm_device_exists".equals(reply.code())) {
            storage.setNeedsKey(true);
            return new Result(DeviceState.enterKey(), KeyProblem.NONE, 0);
        }
        if (reply.status == 403 || "tvpm_invalid_device_key".equals(reply.code())) {
            storage.setNeedsKey(true);
            return new Result(DeviceState.enterKey(), KeyProblem.WRONG_KEY, 0);
        }
        if (reply.status == 429 && key != null) {
            storage.setNeedsKey(true);
            return new Result(DeviceState.enterKey(), KeyProblem.LOCKED, retryAfter(reply));
        }
        // 400 (bad MAC), 429 for a new device, 5xx: treat like no connection.
        if (storage.needsKey()) return new Result(DeviceState.enterKey(), KeyProblem.NO_CONNECTION, 0);
        return new Result(DeviceState.decide(storage.snapshot(), false, nowMs), KeyProblem.NONE, 0);
    }

    private Result fetchConfig(String mac, String appVersion, long nowMs, boolean mayReRegister) {
        String token = storage.token();
        Reply reply;
        try {
            reply = api.config(token, appVersion);
        } catch (IOException e) {
            return new Result(DeviceState.decide(storage.snapshot(), false, nowMs), KeyProblem.NONE, 0);
        }
        if (reply.status == 200 && reply.body.containsKey("status")) {
            Snapshot fresh = Snapshot.fromConfig(reply.body, nowMs);
            Object list = reply.body.get("playlists");
            // Expired and blocked devices get an empty list: their playlists stay, hidden.
            if (fresh.playable() && list instanceof List) {
                book().mergeServer((List<?>) list);
                persist();
            }
            storage.saveSnapshot(fresh);
            return new Result(DeviceState.decide(fresh, true, nowMs), KeyProblem.NONE, 0);
        }
        if (reply.status == 401) {
            // The token was replaced or the device record changed. Keep the stored key, if any.
            storage.clearToken();
            String key = storage.deviceKey();
            if (mayReRegister && key != null) {
                Result registered = register(mac, appVersion, key, nowMs);
                if (registered != null) return registered;
                return fetchConfig(mac, appVersion, nowMs, false);
            }
            storage.setNeedsKey(true);
            return new Result(DeviceState.enterKey(), KeyProblem.NONE, 0);
        }
        return new Result(DeviceState.decide(storage.snapshot(), false, nowMs), KeyProblem.NONE, 0);
    }

    // ------------------------------------------------------------------ outbox

    /** Sends queued changes in order; stops at the first one that cannot reach the website now. */
    private Flush flush(List<Notice> notices) {
        String token = storage.token();
        Snapshot last = storage.snapshot();
        if (token == null || (last != null && !last.playable())) return Flush.STOPPED;
        PlaylistBook b = book();
        for (PlaylistBook.Entry e : b.pending()) {
            Flush step;
            try {
                step = send(token, b, e, notices);
            } catch (IOException offline) {
                step = Flush.STOPPED;
            }
            persist();
            if (step != Flush.DONE) return step;
        }
        return Flush.DONE;
    }

    private Flush send(String token, PlaylistBook b, PlaylistBook.Entry e, List<Notice> notices) throws IOException {
        if (e.serverId == 0) {
            b.markCreateSent(e.pageId);
            persist(); // before the request: a lost answer must be retried with the same client_id
            Map<String, Object> body = e.requestBody();
            body.put("client_id", e.clientId);
            Reply r = api.createPlaylist(token, body);
            Flush stop = stopFor(r);
            if (stop != null) return stop;
            long id = PlaylistBook.number(r.playlist().get("id"));
            if ((r.status != 200 && r.status != 201) || id <= 0) {
                notices.add(new Notice(refusal(r), e.name));
                b.remove(e.pageId); // the website will never take it
                return Flush.DONE;
            }
            b.markCreated(e.pageId, id);
            e.serverId = id;
            boolean tombstone = Boolean.TRUE.equals(r.playlist().get("deleted"));
            if (e.deleted && tombstone) {
                b.remove(e.pageId);
                return Flush.DONE;
            }
            if (!e.deleted && r.status == 201) {
                b.markClean(e.pageId, e.revision);
                return Flush.DONE;
            }
            // 200: the website already had this client_id (a lost answer); an edit or delete
            // made since then follows, and latest change wins.
        }
        if (e.deleted) {
            Reply r = api.deletePlaylist(token, e.serverId, e.changedAt);
            Flush stop = stopFor(r);
            if (stop != null) return stop;
            if (r.status == 200 || r.status == 404) b.markClean(e.pageId, e.revision);
            else b.dropChange(e.pageId, e.revision); // 409: changed later elsewhere, the website's version stays
            b.removeIfDeleted(e.pageId);
            return Flush.DONE;
        }
        Map<String, Object> body = e.requestBody();
        body.put("client_changed_at", e.changedAt);
        if (e.epgUrl == null) body.put("epg_clear", true);
        Reply r = api.updatePlaylist(token, e.serverId, body);
        Flush stop = stopFor(r);
        if (stop != null) return stop;
        if (r.status == 200) {
            b.markClean(e.pageId, e.revision);
        } else if (r.status == 404) {
            b.remove(e.pageId); // gone from the website, for example moved to another MAC
        } else {
            if (!"tvpm_conflict".equals(r.code())) notices.add(new Notice(refusal(r), e.name));
            b.dropChange(e.pageId, e.revision); // the next merge brings back the website's version
        }
        return Flush.DONE;
    }

    /** Answers that stop the whole outbox for now; null when this change got its answer. */
    private static Flush stopFor(Reply r) {
        if (r.status == 401) return Flush.AUTH;
        if (r.status == 403 || r.status == 429) return Flush.STOPPED; // inactive device, rate limit
        return null;
    }

    private static String refusal(Reply r) {
        return "tvpm_playlist_limit".equals(r.code()) ? "limit" : "invalid";
    }

    private static long retryAfter(Reply reply) {
        Object data = reply.body.get("data");
        if (data instanceof Map) {
            Object seconds = ((Map<?, ?>) data).get("retry_after");
            if (seconds instanceof Number) return ((Number) seconds).longValue();
        }
        return 3600;
    }
}
