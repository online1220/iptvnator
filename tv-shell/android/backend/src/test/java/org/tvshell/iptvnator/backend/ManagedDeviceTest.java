package org.tvshell.iptvnator.backend;

import static org.tvshell.iptvnator.backend.TestMain.assertEquals;
import static org.tvshell.iptvnator.backend.TestMain.assertTrue;

import com.sun.net.httpserver.HttpServer;

import org.tvshell.iptvnator.backend.managed.DeviceId;
import org.tvshell.iptvnator.backend.managed.DeviceState;
import org.tvshell.iptvnator.backend.managed.DeviceState.Screen;
import org.tvshell.iptvnator.backend.managed.ManagedSync;
import org.tvshell.iptvnator.backend.managed.ManagedSync.KeyProblem;
import org.tvshell.iptvnator.backend.managed.PluginClient;
import org.tvshell.iptvnator.backend.managed.Snapshot;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Device ID, status decisions, offline grace, registration and reinstall flows (Phase 3). */
public class ManagedDeviceTest {

    private static final long DAY = DeviceState.DAY_MS;
    private static final long NOW = 1_795_000_000_000L; // a fixed device clock
    private static final String MAC = "02:11:22:33:44:55";

    // ------------------------------------------------------------------ device ID

    public void testDeviceIdIsStableValidAndLocallyAdministered() {
        String a = DeviceId.fromSeed("a1b2c3d4e5f60718");
        assertEquals("same seed, same ID", a, DeviceId.fromSeed("A1B2C3D4E5F60718 "));
        assertTrue("format " + a, DeviceId.valid(a));
        int first = Integer.parseInt(a.substring(0, 2), 16);
        assertEquals("unicast + locally administered", 0x02, first & 0x03);
        assertTrue("different seed, different ID", !a.equals(DeviceId.fromSeed("a1b2c3d4e5f60719")));
    }

    public void testUnusableAndroidIds() {
        assertTrue("null", !DeviceId.usable(null));
        assertTrue("empty", !DeviceId.usable(" "));
        assertTrue("known emulator id", !DeviceId.usable("9774d56d682e549c"));
        assertTrue("zeros", !DeviceId.usable("0000000000000000"));
        assertTrue("normal", DeviceId.usable("3f1c9e0a77b2d410"));
        assertTrue("plugin refuses all-zero", !DeviceId.valid("00:00:00:00:00:00"));
    }

    // ------------------------------------------------------------------ status

    public void testTrialShowsDaysLeft() {
        DeviceState.Decision d = DeviceState.decide(snapshot("trial", NOW + 3 * DAY + 1000, 0, false, NOW), true, NOW);
        assertEquals("screen", Screen.PLAY, d.screen);
        assertEquals("status", "trial", d.status);
        assertEquals("days left rounds up", 4L, d.daysLeft);
        assertTrue("online", !d.offline);
    }

    public void testActiveAndLifetime() {
        DeviceState.Decision d = DeviceState.decide(snapshot("active", NOW - DAY, NOW + 30 * DAY, false, NOW), true, NOW);
        assertEquals("active plays", Screen.PLAY, d.screen);
        assertEquals("active", "active", d.status);
        assertEquals("30 days", 30L, d.daysLeft);
        DeviceState.Decision life = DeviceState.decide(snapshot("active", NOW - DAY, 0, true, NOW), true, NOW);
        assertEquals("lifetime plays", Screen.PLAY, life.screen);
        assertTrue("lifetime flag", life.lifetime);
        assertEquals("no countdown", -1L, life.daysLeft);
    }

    public void testExpiredFromServer() {
        DeviceState.Decision d = DeviceState.decide(snapshot("expired", NOW - DAY, 0, false, NOW), true, NOW);
        assertEquals("expired screen", Screen.EXPIRED, d.screen);
        assertEquals("status", "expired", d.status);
    }

    public void testBlocked() {
        DeviceState.Decision d = DeviceState.decide(snapshot("blocked", NOW + 5 * DAY, NOW + 300 * DAY, false, NOW), true, NOW);
        assertEquals("blocked screen", Screen.BLOCKED, d.screen);
        DeviceState.Decision offline = DeviceState.decide(snapshot("blocked", NOW + 5 * DAY, 0, false, NOW - DAY), false, NOW);
        assertEquals("blocked stays blocked offline", Screen.BLOCKED, offline.screen);
    }

    public void testOfflineWithinSevenDaysKeepsPlaying() {
        Snapshot last = snapshot("active", 0, NOW + 60 * DAY, false, NOW - 6 * DAY);
        DeviceState.Decision d = DeviceState.decide(last, false, NOW);
        assertEquals("plays offline", Screen.PLAY, d.screen);
        assertTrue("marked offline", d.offline);
        assertEquals("grace end", last.syncedAtMs + DeviceState.OFFLINE_GRACE_MS, d.graceEndsAtMs);
    }

    public void testOfflineBeyondSevenDaysShowsConnectScreen() {
        Snapshot last = snapshot("active", 0, NOW + 60 * DAY, false, NOW - 7 * DAY - 1);
        assertEquals("connect screen", Screen.OFFLINE, DeviceState.decide(last, false, NOW).screen);
        assertEquals("exactly 7 days still plays", Screen.PLAY,
            DeviceState.decide(snapshot("active", 0, NOW + 60 * DAY, false, NOW - 7 * DAY), false, NOW).screen);
    }

    public void testOfflineTrialThatRanOutIsExpired() {
        Snapshot last = snapshot("trial", NOW - 1, 0, false, NOW - 2 * DAY);
        assertEquals("trial ended while offline", Screen.EXPIRED, DeviceState.decide(last, false, NOW).screen);
    }

    public void testClockMovedBackDoesNotExtendGrace() {
        Snapshot last = snapshot("active", 0, NOW + 60 * DAY, false, NOW + 2 * DAY);
        assertEquals("device clock before last sync", Screen.OFFLINE, DeviceState.decide(last, false, NOW).screen);
    }

    public void testServerClockCorrectsWrongTvClock() {
        // The TV clock is 10 days slow; the server said the trial ends in 2 days of server time.
        long serverNow = NOW + 10 * DAY;
        Snapshot last = new Snapshot("trial", serverNow + 2 * DAY, 0, false, serverNow, NOW);
        DeviceState.Decision d = DeviceState.decide(last, true, NOW);
        assertEquals("days left by server clock", 2L, d.daysLeft);
        assertEquals("ends by server clock", Screen.EXPIRED, DeviceState.decide(last, false, NOW + 3 * DAY).screen);
    }

    public void testNeverSyncedIsOffline() {
        assertEquals("no config yet", Screen.OFFLINE, DeviceState.decide(null, false, NOW).screen);
    }

    // ------------------------------------------------------------------ snapshot

    public void testSnapshotParsesConfigAndRoundTrips() {
        Map<String, Object> body = config("trial", "2026-12-03T16:22:28Z", null, playlist(7, "Main"));
        body.put("server_time", "2026-11-26T16:22:28Z");
        Snapshot s = Snapshot.fromConfig(body, NOW);
        assertEquals("status", "trial", s.status);
        assertEquals("trial end", 1796314948000L, s.trialEndsAtMs);
        assertEquals("server time", 1795710148000L, s.serverTimeMs);
        assertTrue("playlists are not part of the snapshot", s.legacyPlaylists.isEmpty());
        Snapshot back = Snapshot.fromJson(s.toJson());
        assertEquals("round trip status", s.status, back.status);
        assertEquals("round trip synced", s.syncedAtMs, back.syncedAtMs);
        assertTrue("no playlists written", !s.toJson().contains("playlists"));
        assertEquals("server clock for a device time", 1795710148000L + 5000, s.serverTime(NOW + 5000));
        assertEquals("garbage", null, Snapshot.fromJson("not json"));
    }

    // ------------------------------------------------------------------ sync flows

    public void testFirstLaunchRegistersAndStoresTokenAndKey() {
        FakePlugin plugin = new FakePlugin();
        MemoryStorage storage = new MemoryStorage();
        ManagedSync.Result r = new ManagedSync(plugin, storage).sync(MAC, "0.1.0", NOW);
        assertEquals("plays the trial", Screen.PLAY, r.decision.screen);
        assertEquals("one device created", 1, plugin.created);
        assertEquals("token stored", plugin.tokenFor(MAC), storage.token);
        assertEquals("key stored", plugin.keys.get(MAC), storage.key);
        assertTrue("snapshot stored", storage.snapshot != null);
    }

    public void testReinstallAsksForKeyAndNeverCreatesADevice() {
        FakePlugin plugin = new FakePlugin();
        new ManagedSync(plugin, new MemoryStorage()).sync(MAC, "0.1.0", NOW); // the first install
        String realKey = plugin.keys.get(MAC);

        MemoryStorage fresh = new MemoryStorage(); // app data wiped by the reinstall
        ManagedSync sync = new ManagedSync(plugin, fresh);
        ManagedSync.Result r = sync.sync(MAC, "0.1.0", NOW);
        assertEquals("asks for the key", Screen.ENTER_KEY, r.decision.screen);
        assertTrue("remembered", fresh.needsKey);
        assertEquals("next start also asks, without a network call", Screen.ENTER_KEY, sync.cached(NOW).screen);

        String wrong = "000000".equals(realKey) ? "111111" : "000000";
        r = sync.submitKey(MAC, "0.1.0", wrong, NOW);
        assertEquals("wrong key", KeyProblem.WRONG_KEY, r.keyProblem);
        assertEquals("still asking", Screen.ENTER_KEY, r.decision.screen);
        assertEquals("bad format", KeyProblem.INVALID_FORMAT, sync.submitKey(MAC, "0.1.0", "12ab", NOW).keyProblem);

        r = sync.submitKey(MAC, "0.1.0", " " + realKey + " ", NOW);
        assertEquals("plays after the right key", Screen.PLAY, r.decision.screen);
        assertEquals("no new device", 1, plugin.created);
        assertEquals("new token stored", plugin.tokenFor(MAC), fresh.token);
        assertEquals("key stored", realKey, fresh.key);
        assertTrue("no longer asking", !fresh.needsKey);
    }

    public void testKeyLockoutIsReported() {
        FakePlugin plugin = new FakePlugin();
        new ManagedSync(plugin, new MemoryStorage()).sync(MAC, "0.1.0", NOW);
        plugin.locked = true;
        MemoryStorage fresh = new MemoryStorage();
        ManagedSync sync = new ManagedSync(plugin, fresh);
        sync.sync(MAC, "0.1.0", NOW);
        ManagedSync.Result r = sync.submitKey(MAC, "0.1.0", plugin.keys.get(MAC), NOW);
        assertEquals("locked", KeyProblem.LOCKED, r.keyProblem);
        assertEquals("retry after", 3600L, r.retryAfterSeconds);
    }

    public void testReplacedTokenReRegistersWithStoredKey() {
        FakePlugin plugin = new FakePlugin();
        MemoryStorage storage = new MemoryStorage();
        ManagedSync sync = new ManagedSync(plugin, storage);
        sync.sync(MAC, "0.1.0", NOW);
        String old = storage.token;
        plugin.rotate(MAC); // another install of the same MAC re-registered
        ManagedSync.Result r = sync.sync(MAC, "0.1.0", NOW + 1000);
        assertEquals("still plays", Screen.PLAY, r.decision.screen);
        assertTrue("token replaced", !old.equals(storage.token));
        assertEquals("no new device", 1, plugin.created);
    }

    public void testStatusesComeFromConfig() {
        FakePlugin plugin = new FakePlugin();
        MemoryStorage storage = new MemoryStorage();
        ManagedSync sync = new ManagedSync(plugin, storage);
        sync.sync(MAC, "0.1.0", NOW);
        plugin.status = "blocked";
        assertEquals("blocked", Screen.BLOCKED, sync.sync(MAC, "0.1.0", NOW).decision.screen);
        plugin.status = "expired";
        assertEquals("expired", Screen.EXPIRED, sync.sync(MAC, "0.1.0", NOW).decision.screen);
        plugin.status = "active";
        assertEquals("active again", Screen.PLAY, sync.sync(MAC, "0.1.0", NOW).decision.screen);
    }

    public void testOfflineUsesLastGoodConfigForSevenDays() {
        FakePlugin plugin = new FakePlugin();
        MemoryStorage storage = new MemoryStorage();
        ManagedSync sync = new ManagedSync(plugin, storage);
        plugin.status = "active";
        sync.sync(MAC, "0.1.0", NOW);
        plugin.down = true;
        ManagedSync.Result r = sync.sync(MAC, "0.1.0", NOW + 5 * DAY);
        assertEquals("offline, plays", Screen.PLAY, r.decision.screen);
        assertTrue("offline flag", r.decision.offline);
        assertEquals("playlists kept", 1, sync.pageList().size());
        r = sync.sync(MAC, "0.1.0", NOW + 8 * DAY);
        assertEquals("offline too long", Screen.OFFLINE, r.decision.screen);
        plugin.down = false;
        assertEquals("back online", Screen.PLAY, sync.sync(MAC, "0.1.0", NOW + 8 * DAY).decision.screen);
    }

    public void testFirstLaunchWithoutNetworkShowsConnectScreen() {
        FakePlugin plugin = new FakePlugin();
        plugin.down = true;
        assertEquals("connect screen", Screen.OFFLINE,
            new ManagedSync(plugin, new MemoryStorage()).sync(MAC, "0.1.0", NOW).decision.screen);
    }

    // ------------------------------------------------------------------ HTTP client

    public void testPluginClientTalksToTheRestApi() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final List<String> seen = new ArrayList<>();
        server.createContext("/wp-json/tvplayer/v1/register", exchange -> {
            String body = read(exchange.getRequestBody());
            seen.add(exchange.getRequestMethod() + " " + body + " " + exchange.getRequestHeaders().getFirst("Content-Type"));
            respond(exchange, body.contains("device_key") ? 403 : 201,
                body.contains("device_key") ? "{\"code\":\"tvpm_invalid_device_key\"}"
                    : "{\"mac\":\"" + MAC + "\",\"device_key\":\"123456\",\"token\":\"" + hex() + "\",\"status\":\"trial\"}");
        });
        server.createContext("/wp-json/tvplayer/v1/config", exchange -> {
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getQuery() + " "
                + exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 200, "{\"status\":\"trial\",\"playlists\":[]}");
        });
        server.createContext("/broken/wp-json/tvplayer/v1/config", exchange -> respond(exchange, 502, "<html>bad gateway</html>"));
        server.createContext("/moved/wp-json/tvplayer/v1/config", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://evil.example/steal");
            respond(exchange, 302, "");
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PluginClient client = new PluginClient(base + "/", "test");
            ManagedSync.Reply reg = client.register(MAC, "0.1.0", null);
            assertEquals("201", 201, reg.status);
            assertEquals("token parsed", hex(), reg.body.get("token"));
            assertTrue("json body sent", seen.get(0).startsWith("POST {") && seen.get(0).contains("\"mac\":\"" + MAC + "\"")
                && seen.get(0).contains("application/json"));
            assertEquals("403 body", 403, client.register(MAC, null, "000000").status);
            assertEquals("config 200", 200, client.config(hex(), "1.2.3").status);
            assertEquals("bearer and version", "GET app_version=1.2.3 Bearer " + hex(), seen.get(2));
            try {
                new PluginClient(base + "/broken", "test").config(hex(), null);
                throw new TestMain.AssertionFailed("502 should be a connection problem");
            } catch (IOException expected) {
                // treated as offline
            }
            assertEquals("redirect not followed", 302, new PluginClient(base + "/moved", "test").config(hex(), null).status);
        } finally {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static Snapshot snapshot(String status, long trialEnds, long expires, boolean lifetime, long syncedAt) {
        return new Snapshot(status, trialEnds, expires, lifetime, 0, syncedAt);
    }

    private static Map<String, Object> playlist(int id, String name) {
        Map<String, Object> p = new HashMap<>();
        p.put("id", id);
        p.put("name", name);
        p.put("type", "m3u");
        p.put("url", "http://provider.example/get.php?username=u&password=p");
        return p;
    }

    private static Map<String, Object> config(String status, String trialEnds, String expires, Map<String, Object> playlist) {
        Map<String, Object> body = new HashMap<>();
        body.put("status", status);
        body.put("trial_ends_at", trialEnds);
        body.put("expires_at", expires);
        body.put("lifetime", false);
        body.put("playlists", new ArrayList<Object>(Arrays.asList(playlist)));
        return body;
    }

    private static String hex() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 64; i++) s.append("0123456789abcdef".charAt(i % 16));
        return s.toString();
    }

    private static String read(InputStream in) throws IOException {
        byte[] all = in.readAllBytes();
        return new String(all, StandardCharsets.UTF_8);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        exchange.close();
    }


    /**
     * Behaves like the plugin's /register, /config and /playlists for one or more MACs: server
     * clock in whole seconds, client_id idempotency, latest change wins (409 with the server's
     * version), tombstones, the playlist limit, and no credentials for expired or blocked devices.
     */
    static final class FakePlugin implements ManagedSync.Api {
        final Map<String, String> keys = new HashMap<>();
        final Map<String, String> tokens = new HashMap<>();
        final List<Map<String, Object>> rows = new ArrayList<>();
        final List<String> calls = new ArrayList<>();
        int created;
        int counter;
        int nextId = 1;
        int limit = 5;
        long serverNowMs = NOW;
        String status = "trial";
        boolean down;
        boolean locked;
        /** The next POST is stored but its answer never reaches the TV. */
        boolean loseNextCreateAnswer;
        /** After that lost answer the network drops, so the same sync cannot read the config. */
        boolean downAfterLostAnswer;

        FakePlugin() {
            website("Main", "http://provider.example/get.php?username=u&password=p");
        }

        String tokenFor(String mac) {
            return tokens.get(mac);
        }

        void rotate(String mac) {
            tokens.put(mac, newToken());
        }

        private String newToken() {
            String n = Integer.toHexString(++counter);
            StringBuilder t = new StringBuilder();
            while (t.length() + n.length() < 64) t.append('a');
            return t.append(n).toString();
        }

        long nowSec() {
            return serverNowMs / 1000;
        }

        // ---------------------------------------------------------- the website side

        Map<String, Object> website(String name, String url) {
            Map<String, Object> row = new HashMap<>();
            row.put("id", (long) nextId++);
            row.put("name", name);
            row.put("type", "m3u");
            row.put("url", url);
            row.put("position", (long) live().size());
            row.put("source", "website");
            row.put("updated_at", nowSec());
            rows.add(row);
            return row;
        }

        void websiteRename(long id, String name) {
            Map<String, Object> row = row(id);
            row.put("name", name);
            row.put("updated_at", nowSec());
        }

        void websiteDelete(long id) {
            tombstone(row(id));
        }

        Map<String, Object> row(long id) {
            for (Map<String, Object> r : rows) if (((Number) r.get("id")).longValue() == id) return r;
            return null;
        }

        Map<String, Object> byName(String name) {
            for (Map<String, Object> r : live()) if (name.equals(r.get("name"))) return r;
            return null;
        }

        List<Map<String, Object>> live() {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> r : rows) if (!Boolean.TRUE.equals(r.get("deleted"))) out.add(r);
            return out;
        }

        private void tombstone(Map<String, Object> row) {
            row.put("deleted", true);
            for (String secret : new String[] {"name", "url", "server", "username", "password", "epg_url"}) row.remove(secret);
            row.put("updated_at", nowSec());
        }

        private boolean plays() {
            return "trial".equals(status) || "active".equals(status);
        }

        // ---------------------------------------------------------- the app API

        @Override
        public ManagedSync.Reply register(String mac, String appVersion, String key) throws IOException {
            if (down) throw new IOException("offline");
            Map<String, Object> body = new HashMap<>();
            if (keys.containsKey(mac)) {
                if (key == null) return reply(409, "tvpm_device_exists");
                if (locked) {
                    Map<String, Object> data = new HashMap<>();
                    data.put("retry_after", 3600);
                    body.put("code", "tvpm_rate_limited");
                    body.put("data", data);
                    return new ManagedSync.Reply(429, body);
                }
                if (!key.equals(keys.get(mac))) return reply(403, "tvpm_invalid_device_key");
                tokens.put(mac, newToken());
                body.put("device_key", key);
                body.put("token", tokens.get(mac));
                return new ManagedSync.Reply(200, body);
            }
            created++;
            keys.put(mac, String.format("%06d", 100000 + created * 7919 % 900000));
            tokens.put(mac, newToken());
            body.put("device_key", keys.get(mac));
            body.put("token", tokens.get(mac));
            return new ManagedSync.Reply(201, body);
        }

        @Override
        public ManagedSync.Reply config(String token, String appVersion) throws IOException {
            if (down) throw new IOException("offline");
            if (!valid(token)) return reply(401, "tvpm_invalid_token");
            Map<String, Object> body = new HashMap<>();
            body.put("status", status);
            body.put("trial_ends_at", "2027-01-01T00:00:00Z");
            body.put("expires_at", "active".equals(status) ? "2030-01-01T00:00:00Z" : null);
            body.put("lifetime", false);
            body.put("server_time", iso(serverNowMs));
            List<Object> list = new ArrayList<>();
            if (plays()) { // like the plugin: expired and blocked devices get no credentials
                List<Map<String, Object>> liveRows = live();
                liveRows.sort((a, b) -> Long.compare(((Number) a.get("position")).longValue(), ((Number) b.get("position")).longValue()));
                for (Map<String, Object> r : liveRows) list.add(full(r));
                for (Map<String, Object> r : rows) if (Boolean.TRUE.equals(r.get("deleted"))) list.add(full(r));
            }
            body.put("playlists", list);
            return new ManagedSync.Reply(200, body);
        }

        @Override
        public ManagedSync.Reply createPlaylist(String token, Map<String, Object> body) throws IOException {
            ManagedSync.Reply denied = writeCheck(token);
            if (denied != null) return denied;
            String clientId = (String) body.get("client_id");
            calls.add("POST " + clientId);
            for (Map<String, Object> r : rows) {
                if (clientId != null && clientId.equalsIgnoreCase((String) r.get("client_id"))) return answer(200, r);
            }
            if (live().size() >= limit) return reply(409, "tvpm_playlist_limit");
            if (!(body.get("name") instanceof String)) return reply(400, "tvpm_invalid_playlist");
            Map<String, Object> row = new HashMap<>(body);
            row.put("id", (long) nextId++);
            row.put("client_id", clientId == null ? null : clientId.toLowerCase(Locale.ROOT));
            row.put("position", (long) rows.size());
            row.put("source", "tv");
            row.put("updated_at", nowSec());
            rows.add(row);
            if (loseNextCreateAnswer) {
                loseNextCreateAnswer = false;
                if (downAfterLostAnswer) down = true;
                throw new IOException("answer lost");
            }
            return answer(201, row);
        }

        @Override
        public ManagedSync.Reply updatePlaylist(String token, long id, Map<String, Object> body) throws IOException {
            ManagedSync.Reply denied = writeCheck(token);
            if (denied != null) return denied;
            calls.add("PUT " + id + " " + body.get("name"));
            Map<String, Object> row = row(id);
            if (row == null) return reply(404, "tvpm_playlist_not_found");
            ManagedSync.Reply conflict = conflict(row, ((Number) body.get("client_changed_at")).longValue());
            if (conflict != null) return conflict;
            if (Boolean.TRUE.equals(row.get("deleted"))) {
                if (live().size() >= limit) return reply(409, "tvpm_playlist_limit");
                row.remove("deleted");
            }
            for (String field : new String[] {"name", "type", "url", "server", "username", "password", "epg_url"}) {
                if (body.containsKey(field)) row.put(field, body.get(field));
            }
            if (Boolean.TRUE.equals(body.get("epg_clear"))) row.remove("epg_url");
            row.put("updated_at", nowSec());
            return answer(200, row);
        }

        @Override
        public ManagedSync.Reply deletePlaylist(String token, long id, long clientChangedAtMs) throws IOException {
            ManagedSync.Reply denied = writeCheck(token);
            if (denied != null) return denied;
            calls.add("DELETE " + id);
            Map<String, Object> row = row(id);
            if (row == null) return reply(404, "tvpm_playlist_not_found");
            ManagedSync.Reply conflict = conflict(row, clientChangedAtMs);
            if (conflict != null) return conflict;
            if (!Boolean.TRUE.equals(row.get("deleted"))) tombstone(row);
            return answer(200, row);
        }

        private ManagedSync.Reply writeCheck(String token) throws IOException {
            if (down) throw new IOException("offline");
            if (!valid(token)) return reply(401, "tvpm_invalid_token");
            if (!plays()) return reply(403, "tvpm_device_inactive");
            return null;
        }

        /** Latest change wins: the TV time is clamped to the server's now and compared in seconds. */
        private ManagedSync.Reply conflict(Map<String, Object> row, long clientMs) {
            long client = Math.min(clientMs / 1000, nowSec());
            if (client >= ((Number) row.get("updated_at")).longValue()) return null;
            Map<String, Object> data = new HashMap<>();
            data.put("status", 409);
            data.put("playlist", masked(row));
            Map<String, Object> body = new HashMap<>();
            body.put("code", "tvpm_conflict");
            body.put("data", data);
            return new ManagedSync.Reply(409, body);
        }

        private boolean valid(String token) {
            return token != null && tokens.containsValue(token);
        }

        private Map<String, Object> full(Map<String, Object> row) {
            Map<String, Object> out = new HashMap<>(row);
            out.put("updated_at", iso(((Number) row.get("updated_at")).longValue() * 1000));
            if (out.get("client_id") == null) out.remove("client_id");
            return out;
        }

        private Map<String, Object> masked(Map<String, Object> row) {
            Map<String, Object> out = full(row);
            out.remove("password");
            out.remove("url");
            return out;
        }

        private ManagedSync.Reply answer(int status, Map<String, Object> row) {
            Map<String, Object> body = new HashMap<>();
            body.put("playlist", masked(row));
            body.put("server_time", iso(serverNowMs));
            return new ManagedSync.Reply(status, body);
        }

        private static ManagedSync.Reply reply(int status, String code) {
            Map<String, Object> body = new HashMap<>();
            body.put("code", code);
            return new ManagedSync.Reply(status, body);
        }

        static String iso(long ms) {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
            f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            return f.format(new java.util.Date(ms));
        }
    }

    static final class MemoryStorage implements ManagedSync.Storage {
        String token;
        String key;
        Snapshot snapshot;
        boolean needsKey;
        String playlists;

        @Override public String token() { return token; }
        @Override public String deviceKey() { return key; }
        @Override public void saveCredentials(String token, String deviceKey) { this.token = token; this.key = deviceKey; }
        @Override public void clearToken() { token = null; }
        @Override public Snapshot snapshot() { return snapshot; }
        @Override public void saveSnapshot(Snapshot snapshot) { this.snapshot = snapshot; }
        @Override public boolean needsKey() { return needsKey; }
        @Override public void setNeedsKey(boolean needsKey) { this.needsKey = needsKey; }
        @Override public String playlists() { return playlists; }
        @Override public void savePlaylists(String json) { playlists = json; }
    }
}
