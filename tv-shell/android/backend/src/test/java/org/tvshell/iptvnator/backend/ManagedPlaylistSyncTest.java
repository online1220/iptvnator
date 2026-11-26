package org.tvshell.iptvnator.backend;

import static org.tvshell.iptvnator.backend.TestMain.assertEquals;
import static org.tvshell.iptvnator.backend.TestMain.assertTrue;

import com.sun.net.httpserver.HttpServer;

import org.tvshell.iptvnator.backend.ManagedDeviceTest.FakePlugin;
import org.tvshell.iptvnator.backend.ManagedDeviceTest.MemoryStorage;
import org.tvshell.iptvnator.backend.managed.DeviceState.Screen;
import org.tvshell.iptvnator.backend.managed.ManagedSync;
import org.tvshell.iptvnator.backend.managed.PlaylistBook;
import org.tvshell.iptvnator.backend.managed.PluginClient;
import org.tvshell.iptvnator.backend.managed.Snapshot;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Two-way playlist sync (Phase 3 revision): TV changes, outbox, merge, latest change wins. */
public class ManagedPlaylistSyncTest {

    private static final long NOW = 1_795_000_000_000L;
    private static final long MIN = 60_000L;
    private static final String MAC = "02:11:22:33:44:55";
    private static final String UUID_RE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    private FakePlugin plugin;
    private MemoryStorage storage;
    private ManagedSync sync;

    /** A registered trial device that synced once: it has the website's "Main" playlist. */
    private void start() {
        plugin = new FakePlugin();
        storage = new MemoryStorage();
        sync = new ManagedSync(plugin, storage);
        assertEquals("plays", Screen.PLAY, sync.sync(MAC, "0.1.0", NOW).decision.screen);
    }

    private ManagedSync.Result syncAt(long deviceMs) {
        return sync.sync(MAC, "0.1.0", deviceMs);
    }

    // ------------------------------------------------------------------ add, edit, delete

    public void testTvAddIsSentWithAUuidClientId() {
        start();
        assertEquals("saved", null, sync.save(xtream("local-1", "Sports"), NOW + MIN));
        assertEquals("shown at once, before any network call", 2, sync.pageList().size());
        syncAt(NOW + 2 * MIN);
        Map<String, Object> row = plugin.byName("Sports");
        assertTrue("created on the website", row != null);
        assertTrue("client_id is a UUID", String.valueOf(row.get("client_id")).matches(UUID_RE));
        assertEquals("tagged as added on the TV", "tv", row.get("source"));
        assertEquals("nothing left to send", 0, sync.book().pendingCount());
        assertEquals("keeps the web app's ID", "local-1", page(sync, "Sports").get("id"));
    }

    public void testLostCreateAnswerIsRecognisedByClientId() {
        start();
        sync.save(m3u("local-1", "News", "http://provider.example/news.m3u"), NOW + MIN);
        plugin.loseNextCreateAnswer = true; // stored on the server, answer lost on the way back
        syncAt(NOW + 2 * MIN);
        assertEquals("one playlist on the website", 2, plugin.live().size());
        assertEquals("the config shows it with our client_id: settled", 0, sync.book().pendingCount());
        assertEquals("keeps the web app's ID", "local-1", page(sync, "News").get("id"));
        assertEquals("one playlist on the TV", 2, sync.pageList().size());
    }

    public void testRetriedCreateNeverMakesADuplicate() {
        start();
        sync.save(m3u("local-1", "News", "http://provider.example/news.m3u"), NOW + MIN);
        plugin.loseNextCreateAnswer = true;
        plugin.downAfterLostAnswer = true; // and the config call fails too
        syncAt(NOW + 2 * MIN);
        assertEquals("still queued after the lost answer", 1, sync.book().pendingCount());
        plugin.down = false;
        syncAt(NOW + 3 * MIN);
        assertEquals("one playlist on the website", 2, plugin.live().size());
        assertEquals("same client_id both times", plugin.calls.get(0).substring(5), plugin.calls.get(1).substring(5));
        assertEquals("one playlist on the TV", 2, sync.pageList().size());
        assertEquals("settled", 0, sync.book().pendingCount());
    }

    public void testTvEditAndDeleteReachTheWebsite() {
        start();
        String main = (String) page(sync, "Main").get("id");
        assertEquals("website playlist keeps the Phase 3 page ID", "tvpm-1", main);
        assertEquals("edit", null, sync.save(m3u(main, "Main HD", "http://provider.example/hd.m3u"), NOW + MIN));
        plugin.serverNowMs = NOW + 2 * MIN;
        syncAt(NOW + 2 * MIN);
        assertEquals("renamed on the website", "Main HD", plugin.row(1).get("name"));
        assertEquals("new URL on the website", "http://provider.example/hd.m3u", plugin.row(1).get("url"));

        assertTrue("delete known", sync.delete(main, NOW + 3 * MIN));
        assertEquals("hidden at once", 0, sync.pageList().size());
        plugin.serverNowMs = NOW + 4 * MIN;
        syncAt(NOW + 4 * MIN);
        assertTrue("tombstone on the website", Boolean.TRUE.equals(plugin.row(1).get("deleted")));
        assertEquals("forgotten on the TV", 0, sync.book().size());
    }

    public void testOfflineChangesAreQueuedAndSentLater() {
        start();
        plugin.down = true;
        sync.save(m3u("local-1", "A", "http://provider.example/a.m3u"), NOW + MIN);
        sync.save(m3u("local-1", "A2", "http://provider.example/a.m3u"), NOW + 2 * MIN);
        sync.delete("tvpm-1", NOW + 3 * MIN);
        ManagedSync.Result offline = syncAt(NOW + 4 * MIN);
        assertEquals("keeps playing offline", Screen.PLAY, offline.decision.screen);
        assertTrue("offline", offline.decision.offline);
        assertEquals("both changes waiting", 2, sync.book().pendingCount());
        assertEquals("the TV shows its own state", "A2", ((Map<?, ?>) sync.pageList().get(0)).get("name"));

        // Survives an app restart: the outbox is stored.
        ManagedSync restarted = new ManagedSync(plugin, storage);
        assertEquals("still waiting after restart", 2, restarted.book().pendingCount());

        plugin.down = false;
        plugin.serverNowMs = NOW + 10 * MIN;
        restarted.sync(MAC, "0.1.0", NOW + 10 * MIN);
        assertEquals("one create, not two", 1, count(plugin.calls, "POST"));
        assertTrue("created with the latest name", plugin.byName("A2") != null);
        assertTrue("website playlist deleted", Boolean.TRUE.equals(plugin.row(1).get("deleted")));
        assertEquals("outbox empty", 0, restarted.book().pendingCount());
    }

    public void testAddThenDeleteOfflineNeverReachesTheWebsite() {
        start();
        plugin.down = true;
        sync.save(m3u("local-1", "Temp", "http://provider.example/t.m3u"), NOW + MIN);
        assertTrue("deleted", sync.delete("local-1", NOW + 2 * MIN));
        plugin.down = false;
        syncAt(NOW + 3 * MIN);
        assertEquals("no call for it", 0, plugin.calls.size());
    }

    // ------------------------------------------------------------------ website changes and merge

    public void testWebsiteAddEditAndDeleteReachTheTv() {
        start();
        plugin.website("Kids", "http://provider.example/kids.m3u");
        plugin.websiteRename(1, "Main (new)");
        syncAt(NOW + MIN);
        assertEquals("added", 2, sync.pageList().size());
        assertEquals("renamed", "tvpm-1", page(sync, "Main (new)").get("id"));
        plugin.websiteDelete(2);
        syncAt(NOW + 2 * MIN);
        assertEquals("tombstone removes it", 1, sync.pageList().size());
        assertTrue("the deleted one", page(sync, "Kids") == null);
    }

    public void testLatestChangeWinsBothWays() {
        start();
        // The TV edit is older than the website edit: the website's version stays.
        sync.save(m3u("tvpm-1", "TV name", "http://provider.example/get.php?username=u&password=p"), NOW + MIN);
        plugin.serverNowMs = NOW + 2 * MIN;
        plugin.websiteRename(1, "Website name");
        plugin.serverNowMs = NOW + 3 * MIN;
        ManagedSync.Result r = syncAt(NOW + 3 * MIN);
        assertEquals("website kept", "Website name", plugin.row(1).get("name"));
        assertEquals("TV took the newer website version", "Website name", ((Map<?, ?>) sync.pageList().get(0)).get("name"));
        assertTrue("a conflict is not an error to report", r.notices.isEmpty());

        // The TV edit is newer: it is applied.
        sync.save(m3u("tvpm-1", "TV again", "http://provider.example/get.php?username=u&password=p"), NOW + 5 * MIN);
        plugin.serverNowMs = NOW + 6 * MIN;
        syncAt(NOW + 6 * MIN);
        assertEquals("TV edit applied", "TV again", plugin.row(1).get("name"));
    }

    public void testNewerTvEditBringsBackAWebsiteDeletion() {
        start();
        plugin.websiteDelete(1); // deleted on the website at NOW
        sync.save(m3u("tvpm-1", "Keep me", "http://provider.example/k.m3u"), NOW + MIN); // edited later on the TV
        plugin.serverNowMs = NOW + 2 * MIN;
        syncAt(NOW + 2 * MIN);
        assertTrue("restored", !Boolean.TRUE.equals(plugin.row(1).get("deleted")));
        assertEquals("with the TV's values", "Keep me", plugin.row(1).get("name"));
        assertEquals("still on the TV", 1, sync.pageList().size());
    }

    public void testChangeTimeUsesTheServerClock() {
        plugin = new FakePlugin();
        storage = new MemoryStorage();
        sync = new ManagedSync(plugin, storage);
        long tvSlow = 3 * 60 * MIN; // the TV clock is 3 hours behind the server
        plugin.serverNowMs = NOW;
        sync.sync(MAC, "0.1.0", NOW - tvSlow);
        // Website edit at server NOW + 1 min; TV edit 2 minutes later in real time.
        plugin.serverNowMs = NOW + MIN;
        plugin.websiteRename(1, "Website");
        sync.save(m3u("tvpm-1", "TV", "http://provider.example/get.php?username=u&password=p"), NOW - tvSlow + 3 * MIN);
        PlaylistBook.Entry e = sync.book().get("tvpm-1");
        assertEquals("changedAt is in server time", NOW + 3 * MIN, e.changedAt);
        plugin.serverNowMs = NOW + 4 * MIN;
        sync.sync(MAC, "0.1.0", NOW - tvSlow + 4 * MIN);
        assertEquals("the later TV change wins despite the slow clock", "TV", plugin.row(1).get("name"));
    }

    // ------------------------------------------------------------------ status

    public void testBlockedAndExpiredKeepPlaylistsHidden() {
        start();
        sync.save(m3u("local-1", "Mine", "http://provider.example/m.m3u"), NOW + MIN);
        syncAt(NOW + MIN);
        plugin.status = "blocked";
        assertEquals("blocked", Screen.BLOCKED, syncAt(NOW + 2 * MIN).decision.screen);
        assertEquals("nothing wiped while blocked", 2, sync.pageList().size());
        plugin.status = "expired";
        assertEquals("expired", Screen.EXPIRED, syncAt(NOW + 3 * MIN).decision.screen);
        assertEquals("nothing wiped while expired", 2, sync.pageList().size());
        plugin.status = "active";
        assertEquals("active again", Screen.PLAY, syncAt(NOW + 4 * MIN).decision.screen);
        assertEquals("all back", 2, sync.pageList().size());
    }

    public void testChangesWaitWhileTheDeviceIsInactive() {
        start();
        plugin.status = "expired";
        syncAt(NOW + MIN);
        sync.save(m3u("local-1", "Later", "http://provider.example/l.m3u"), NOW + 2 * MIN);
        syncAt(NOW + 3 * MIN);
        assertEquals("not sent while expired", 0, count(plugin.calls, "POST"));
        plugin.status = "active";
        syncAt(NOW + 4 * MIN); // config says active; the next sync sends it
        syncAt(NOW + 5 * MIN);
        assertTrue("sent after renewal", plugin.byName("Later") != null);
    }

    // ------------------------------------------------------------------ refusals and validation

    public void testPlaylistLimitIsReported() {
        start();
        plugin.limit = 1;
        sync.save(m3u("local-1", "Too many", "http://provider.example/x.m3u"), NOW + MIN);
        ManagedSync.Result r = syncAt(NOW + 2 * MIN);
        assertEquals("one notice", 1, r.notices.size());
        assertEquals("limit", "limit", r.notices.get(0).code);
        assertEquals("names the playlist", "Too many", r.notices.get(0).name);
        assertEquals("removed on the TV", 1, sync.pageList().size());
        assertEquals("not retried", 0, sync.book().pendingCount());
    }

    public void testOnlyM3uUrlAndXtreamAreAccepted() {
        start();
        Map<String, Object> stalker = new HashMap<>();
        stalker.put("id", "s1");
        stalker.put("name", "Portal");
        stalker.put("type", "stalker");
        stalker.put("url", "http://portal.example/c/");
        assertEquals("stalker refused", "type", sync.save(stalker, NOW));
        Map<String, Object> file = m3u("f1", "Local file", null);
        assertEquals("no web address refused", "invalid", sync.save(file, NOW));
        assertEquals("file URL refused", "invalid", sync.save(m3u("f2", "File", "file:///sdcard/list.m3u"), NOW));
        Map<String, Object> noPassword = xtream("x1", "X");
        noPassword.remove("password");
        assertEquals("xtream needs a password", "invalid", sync.save(noPassword, NOW));
        assertEquals("website IDs cannot be invented", "id", sync.save(m3u("tvpm-99", "Fake", "http://a.example/"), NOW));
        assertEquals("nothing stored", 1, sync.pageList().size());
    }

    // ------------------------------------------------------------------ storage

    public void testPhase3SnapshotSeedsTheBook() {
        MemoryStorage old = new MemoryStorage();
        old.snapshot = Snapshot.fromJson("{\"status\":\"active\",\"syncedAtMs\":" + NOW + ",\"playlists\":["
            + "{\"id\":7,\"name\":\"Old\",\"type\":\"m3u\",\"position\":0,\"url\":\"http://provider.example/o.m3u\"}]}");
        ManagedSync migrated = new ManagedSync(new FakePlugin(), old);
        List<Object> list = migrated.pageList();
        assertEquals("kept", 1, list.size());
        assertEquals("same page ID as Phase 3", "tvpm-7", ((Map<?, ?>) list.get(0)).get("id"));
        assertTrue("stored in the new place", old.playlists != null);
    }

    public void testTvPlaylistAfterReinstallUsesItsClientId() {
        start();
        sync.save(m3u("local-1", "Mine", "http://provider.example/m.m3u"), NOW + MIN);
        syncAt(NOW + MIN);
        String clientId = (String) plugin.byName("Mine").get("client_id");
        MemoryStorage fresh = new MemoryStorage();
        fresh.token = storage.token;
        fresh.key = storage.key;
        ManagedSync reinstalled = new ManagedSync(plugin, fresh);
        reinstalled.sync(MAC, "0.1.0", NOW + 2 * MIN);
        Map<?, ?> mine = page(reinstalled, "Mine");
        assertEquals("stable page ID from client_id", "tvpm-" + clientId, mine.get("id"));
        reinstalled.save(m3u("tvpm-" + clientId, "Mine 2", "http://provider.example/m.m3u"), NOW + 3 * MIN);
        plugin.serverNowMs = NOW + 3 * MIN;
        reinstalled.sync(MAC, "0.1.0", NOW + 3 * MIN);
        assertTrue("edit goes to the same website playlist", plugin.byName("Mine 2") != null);
        assertEquals("no extra create", 1, count(plugin.calls, "POST"));
    }

    public void testBookRoundTripsAndIgnoresGarbage() {
        PlaylistBook book = new PlaylistBook();
        book.save(xtream("x", "Xtream"), NOW);
        PlaylistBook back = PlaylistBook.fromJson(book.toJson());
        PlaylistBook.Entry e = back.get("x");
        assertEquals("password kept", "secret", e.password);
        assertTrue("still pending", e.dirty);
        assertEquals("same client_id", book.get("x").clientId, e.clientId);
        assertEquals("garbage", 0, PlaylistBook.fromJson("{oops").size());
    }

    public void testPluginClientWriteRoutes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final List<String> seen = new ArrayList<>();
        server.createContext("/wp-json/tvplayer/v1/playlists", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " " + body + " "
                + exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] out = "{\"playlist\":{\"id\":12},\"server_time\":\"2026-11-26T18:04:06Z\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders("POST".equals(exchange.getRequestMethod()) ? 201 : 200, out.length);
            try (OutputStream o = exchange.getResponseBody()) { o.write(out); }
            exchange.close();
        });
        server.start();
        try {
            PluginClient client = new PluginClient("http://127.0.0.1:" + server.getAddress().getPort(), "test");
            Map<String, Object> body = new HashMap<>();
            body.put("name", "N");
            body.put("client_id", "3f2c1a9e-7b4d-4c8e-9a1f-0e6d2b5c8a71");
            assertEquals("201", 201, client.createPlaylist("tok", body).status);
            body.put("client_changed_at", 1764180245000L);
            assertEquals("put", 200, client.updatePlaylist("tok", 12, body).status);
            assertEquals("delete", 200, client.deletePlaylist("tok", 12, 1764180245000L).status);
            assertTrue("POST with client_id and bearer", seen.get(0).startsWith("POST /wp-json/tvplayer/v1/playlists {")
                && seen.get(0).contains("\"client_id\":\"3f2c1a9e") && seen.get(0).endsWith("Bearer tok"));
            assertTrue("PUT to the id with the change time", seen.get(1).startsWith("PUT /wp-json/tvplayer/v1/playlists/12 {")
                && seen.get(1).contains("\"client_changed_at\":1764180245000"));
            assertTrue("DELETE carries the time in the query", seen.get(2).startsWith(
                "DELETE /wp-json/tvplayer/v1/playlists/12?client_changed_at=1764180245000  Bearer tok"));
        } finally {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static Map<String, Object> m3u(String id, String name, String url) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("type", "m3u");
        if (url != null) m.put("url", url);
        return m;
    }

    private static Map<String, Object> xtream(String id, String name) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("type", "xtream");
        m.put("server", "http://provider.example:8080/");
        m.put("username", "demo");
        m.put("password", "secret");
        return m;
    }

    private static Map<?, ?> page(ManagedSync sync, String name) {
        for (Object o : sync.pageList()) if (name.equals(((Map<?, ?>) o).get("name"))) return (Map<?, ?>) o;
        return null;
    }

    private static int count(List<String> calls, String prefix) {
        int n = 0;
        for (String c : calls) if (c.startsWith(prefix)) n++;
        return n;
    }
}
