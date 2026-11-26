package org.tvshell.iptvnator.backend.managed;

import org.tvshell.iptvnator.backend.Json;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The TV's own copy of its playlists plus the changes not yet accepted by the website (the
 * outbox). Two-way sync: the web app saves and deletes here, {@link ManagedSync} sends the
 * outbox and merges {@code GET /config} back in. Latest change wins on the server; this class
 * only records when each local change was made (server clock estimate).
 *
 * Thread-safe: the web app's bridge calls and the sync worker share one instance.
 */
public final class PlaylistBook {

    /** Page IDs for playlists that came from the website (Phase 3 used the same form). */
    public static final String PAGE_PREFIX = "tvpm-";
    static final int MAX_NAME = 190;

    /** One playlist. Copies are handed out; the book's own entries are never exposed. */
    public static final class Entry {
        /** The ID the web app stores the playlist under. */
        public String pageId;
        /** UUID sent as client_id on create; null for playlists made on the website. */
        public String clientId;
        /** The plugin's playlist ID, 0 until the website accepted the create. */
        public long serverId;
        public String name;
        public String type; // m3u | xtream
        public String url;
        public String server;
        public String username;
        public String password;
        public String epgUrl;
        public int position;
        /** True while a local change waits for the website. */
        public boolean dirty;
        /** Deleted on the TV, waiting for the website (hidden from the web app). */
        public boolean deleted;
        /** A POST may have reached the server, so a retry must carry the same client_id. */
        public boolean createSent;
        /** When the user made the last local change, in server time (ms). */
        public long changedAt;
        /** Bumped on every local change, so an answer to an older request does not clear a newer one. */
        public long revision;

        Entry copy() {
            Entry e = new Entry();
            e.pageId = pageId; e.clientId = clientId; e.serverId = serverId; e.name = name; e.type = type;
            e.url = url; e.server = server; e.username = username; e.password = password; e.epgUrl = epgUrl;
            e.position = position; e.dirty = dirty; e.deleted = deleted; e.createSent = createSent;
            e.changedAt = changedAt; e.revision = revision;
            return e;
        }

        boolean sameContent(Entry o) {
            return Objects.equals(name, o.name) && Objects.equals(type, o.type) && Objects.equals(url, o.url)
                && Objects.equals(server, o.server) && Objects.equals(username, o.username)
                && Objects.equals(password, o.password) && Objects.equals(epgUrl, o.epgUrl);
        }

        void takeContent(Entry o) {
            name = o.name; type = o.type; url = o.url; server = o.server; username = o.username;
            password = o.password; epgUrl = o.epgUrl;
        }

        /** Fields for POST/PUT /playlists. Every field is sent: a restored tombstone keeps no secrets. */
        public Map<String, Object> requestBody() {
            Map<String, Object> body = Json.object();
            body.put("name", name);
            body.put("type", type);
            if ("m3u".equals(type)) {
                body.put("url", url);
            } else {
                body.put("server", server);
                body.put("username", username);
                body.put("password", password);
            }
            if (epgUrl != null) body.put("epg_url", epgUrl);
            return body;
        }

        /** What the web app receives (provider secrets included; never the token or the key). */
        Map<String, Object> toPage() {
            Map<String, Object> out = requestBody();
            out.put("id", pageId);
            out.put("position", position);
            if (epgUrl == null) out.put("epg_url", null);
            return out;
        }
    }

    private final List<Entry> entries = new ArrayList<>();

    // ------------------------------------------------------------------ web app changes

    /**
     * Adds or edits a playlist from the web app. Null when stored (or nothing changed), otherwise
     * why it was refused: {@code invalid}, {@code type} (not M3U URL or Xtream) or {@code id}.
     */
    public synchronized String save(Map<?, ?> change, long changedAt) {
        String pageId = text(change.get("id"));
        if (pageId == null || !pageId.matches("[A-Za-z0-9._:-]{1,100}")) return "id";
        Entry next = new Entry();
        String problem = fill(next, change);
        if (problem != null) return problem;
        Entry current = byPageId(pageId);
        if (current == null) {
            // Website playlists carry this prefix; the web app may not invent one.
            if (pageId.startsWith(PAGE_PREFIX) && !pageId.matches(PAGE_PREFIX + "[0-9a-f-]{36}")) return "id";
            next.pageId = pageId;
            next.clientId = UUID.randomUUID().toString();
            next.position = nextPosition();
            touch(next, changedAt);
            entries.add(next);
            return null;
        }
        if (!current.deleted && current.sameContent(next)) return null;
        current.takeContent(next);
        current.deleted = false;
        touch(current, changedAt);
        return null;
    }

    /** Deletes a playlist from the web app. False when the book does not know the ID. */
    public synchronized boolean delete(String pageId, long changedAt) {
        Entry current = byPageId(pageId);
        if (current == null || current.deleted) return false;
        if (current.serverId == 0 && !current.createSent) {
            entries.remove(current); // never left the TV
            return true;
        }
        current.deleted = true;
        touch(current, changedAt);
        return true;
    }

    private static void touch(Entry e, long changedAt) {
        e.dirty = true;
        e.changedAt = changedAt;
        e.revision++;
    }

    // ------------------------------------------------------------------ outbox answers

    /** Copies of every change still waiting for the website, oldest position first. */
    public synchronized List<Entry> pending() {
        List<Entry> out = new ArrayList<>();
        for (Entry e : sorted()) if (e.dirty) out.add(e.copy());
        return out;
    }

    public synchronized int pendingCount() {
        int n = 0;
        for (Entry e : entries) if (e.dirty) n++;
        return n;
    }

    /** Called before a POST is sent: from now on a retry must reuse the client_id. */
    public synchronized void markCreateSent(String pageId) {
        Entry e = byPageId(pageId);
        if (e != null) e.createSent = true;
    }

    /** The website accepted (or already had) the create. */
    public synchronized void markCreated(String pageId, long serverId) {
        Entry e = byPageId(pageId);
        if (e != null) e.serverId = serverId;
    }

    /** The website accepted the change sent at {@code revision}; a newer local change stays pending. */
    public synchronized void markClean(String pageId, long revision) {
        Entry e = byPageId(pageId);
        if (e != null && e.revision == revision) e.dirty = false;
    }

    /**
     * The website keeps its own version (conflict or refusal) of the change sent at
     * {@code revision}: the next merge takes it. A newer local change stays pending.
     */
    public synchronized void dropChange(String pageId, long revision) {
        Entry e = byPageId(pageId);
        if (e == null || e.revision != revision) return;
        if (e.serverId == 0) {
            entries.remove(e);
            return;
        }
        e.dirty = false;
        e.deleted = false;
    }

    /** A delete the website confirmed (and nothing newer on the TV): forget the playlist. */
    public synchronized void removeIfDeleted(String pageId) {
        Entry e = byPageId(pageId);
        if (e != null && e.deleted && !e.dirty) entries.remove(e);
    }

    public synchronized void remove(String pageId) {
        Entry e = byPageId(pageId);
        if (e != null) entries.remove(e);
    }

    // ------------------------------------------------------------------ website list

    /**
     * Merges a {@code /config} playlist list (live items and tombstones). Entries with a pending
     * local change are kept as they are: sending them decides who wins. Only call this for a
     * device that may play; expired and blocked devices get an empty list that must not wipe anything.
     */
    public synchronized void mergeServer(List<?> items) {
        Set<Entry> seen = new HashSet<>();
        for (Object raw : items) {
            if (!(raw instanceof Map)) continue;
            Map<?, ?> item = (Map<?, ?>) raw;
            long id = number(item.get("id"));
            if (id <= 0) continue;
            String clientId = text(item.get("client_id"));
            if (clientId != null) clientId = clientId.toLowerCase(Locale.ROOT);
            Entry local = byServerId(id);
            if (local == null && clientId != null) local = byClientId(clientId);
            boolean tombstone = Boolean.TRUE.equals(item.get("deleted"));
            if (local != null) {
                seen.add(local);
                local.serverId = id;
                if (clientId != null) local.clientId = clientId;
                if (tombstone && (!local.dirty || local.deleted)) {
                    entries.remove(local); // deleted here or there, and nothing newer on the TV
                    continue;
                }
                if (tombstone) continue; // a newer TV edit may bring it back; the outbox decides
                Entry server = new Entry();
                if (fill(server, item) != null) continue; // malformed: keep what the TV has
                if (local.dirty && !local.deleted && local.sameContent(server)) local.dirty = false;
                if (local.dirty) continue; // the outbox decides; latest change wins on the server
                local.takeContent(server);
                local.position = (int) number(item.get("position"));
                continue;
            }
            if (tombstone) continue;
            Entry fresh = new Entry();
            if (fill(fresh, item) != null) continue;
            fresh.serverId = id;
            fresh.clientId = clientId;
            fresh.pageId = PAGE_PREFIX + (clientId != null ? clientId : String.valueOf(id));
            fresh.position = (int) number(item.get("position"));
            if (byPageId(fresh.pageId) != null) continue;
            entries.add(fresh);
            seen.add(fresh);
        }
        // Website playlists that are gone without a tombstone (for example moved to another MAC).
        List<Entry> gone = new ArrayList<>();
        for (Entry e : entries) if (e.serverId > 0 && !e.dirty && !seen.contains(e)) gone.add(e);
        entries.removeAll(gone);
    }

    // ------------------------------------------------------------------ web app view

    /** Live playlists for the web app, in website order (TV additions last until synced). */
    public synchronized List<Object> pageList() {
        List<Object> out = new ArrayList<>();
        int position = 0;
        for (Entry e : sorted()) {
            if (e.deleted) continue;
            Map<String, Object> item = e.toPage();
            item.put("position", position++);
            out.add(item);
        }
        return out;
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized Entry get(String pageId) {
        Entry e = byPageId(pageId);
        return e == null ? null : e.copy();
    }

    // ------------------------------------------------------------------ storage

    public synchronized String toJson() {
        List<Object> list = new ArrayList<>();
        for (Entry e : entries) {
            Map<String, Object> m = e.toPage();
            m.put("clientId", e.clientId);
            m.put("serverId", e.serverId);
            m.put("dirty", e.dirty);
            m.put("deleted", e.deleted);
            m.put("createSent", e.createSent);
            m.put("changedAt", e.changedAt);
            m.put("revision", e.revision);
            m.put("position", e.position);
            list.add(m);
        }
        Map<String, Object> out = Json.object();
        out.put("version", 1);
        out.put("entries", list);
        return Json.write(out);
    }

    /** An empty book when the text is missing or unreadable. */
    public static PlaylistBook fromJson(String text) {
        PlaylistBook book = new PlaylistBook();
        if (text == null) return book;
        try {
            Object parsed = Json.parse(text);
            Object list = parsed instanceof Map ? ((Map<?, ?>) parsed).get("entries") : null;
            if (!(list instanceof List)) return book;
            for (Object raw : (List<?>) list) {
                if (!(raw instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) raw;
                Entry e = new Entry();
                if (fill(e, m) != null) continue;
                e.pageId = text(m.get("id"));
                if (e.pageId == null || book.byPageId(e.pageId) != null) continue;
                e.clientId = text(m.get("clientId"));
                e.serverId = number(m.get("serverId"));
                e.position = (int) number(m.get("position"));
                e.dirty = Boolean.TRUE.equals(m.get("dirty"));
                e.deleted = Boolean.TRUE.equals(m.get("deleted"));
                e.createSent = Boolean.TRUE.equals(m.get("createSent"));
                e.changedAt = number(m.get("changedAt"));
                e.revision = number(m.get("revision"));
                if (e.serverId == 0 && e.clientId == null) continue;
                book.entries.add(e);
            }
        } catch (RuntimeException unreadable) {
            return new PlaylistBook();
        }
        return book;
    }

    // ------------------------------------------------------------------ validation

    /** Same rules as the plugin: name, M3U URL or Xtream server/user/password, optional EPG URL. */
    static String fill(Entry e, Map<?, ?> m) {
        String name = text(m.get("name"));
        String type = text(m.get("type"));
        if (name == null || name.length() > MAX_NAME) return "invalid";
        e.name = name;
        String epg = text(m.get("epg_url"));
        if (epg != null && !httpUrl(epg)) return "invalid";
        e.epgUrl = epg;
        if ("m3u".equals(type)) {
            String url = text(m.get("url"));
            if (url == null || !httpUrl(url)) return "invalid";
            e.type = "m3u";
            e.url = url;
            e.server = e.username = e.password = null;
            return null;
        }
        if ("xtream".equals(type)) {
            String server = text(m.get("server"));
            while (server != null && server.endsWith("/")) server = server.substring(0, server.length() - 1);
            String username = text(m.get("username"));
            Object password = m.get("password");
            if (server == null || server.length() > 255 || !httpUrl(server)) return "invalid";
            if (username == null || username.length() > MAX_NAME) return "invalid";
            if (!(password instanceof String) || ((String) password).isEmpty()) return "invalid";
            e.type = "xtream";
            e.server = server;
            e.username = username;
            e.password = (String) password;
            e.url = null;
            return null;
        }
        return "type";
    }

    static boolean httpUrl(String value) {
        if (value.length() > 2048 || value.matches(".*\\s.*")) return false;
        try {
            URI uri = new URI(value);
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && uri.getHost() != null && !uri.getHost().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ helpers

    private List<Entry> sorted() {
        List<Entry> copy = new ArrayList<>(entries);
        Collections.sort(copy, Comparator.<Entry>comparingInt(e -> e.serverId == 0 ? Integer.MAX_VALUE : e.position)
            .thenComparingInt(e -> e.position)
            .thenComparing(e -> e.pageId));
        return copy;
    }

    private int nextPosition() {
        int max = -1;
        for (Entry e : entries) max = Math.max(max, e.position);
        return max + 1;
    }

    private Entry byPageId(String pageId) {
        if (pageId == null) return null;
        for (Entry e : entries) if (pageId.equals(e.pageId)) return e;
        return null;
    }

    private Entry byServerId(long id) {
        for (Entry e : entries) if (e.serverId == id) return e;
        return null;
    }

    private Entry byClientId(String clientId) {
        for (Entry e : entries) if (clientId.equalsIgnoreCase(e.clientId)) return e;
        return null;
    }

    static String text(Object value) {
        if (!(value instanceof String)) return null;
        String s = ((String) value).trim();
        return s.isEmpty() ? null : s;
    }

    static long number(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String) {
            try {
                return Long.parseLong(((String) value).trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }
}
