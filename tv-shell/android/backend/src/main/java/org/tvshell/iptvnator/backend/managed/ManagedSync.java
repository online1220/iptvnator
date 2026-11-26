package org.tvshell.iptvnator.backend.managed;

import java.io.IOException;
import java.util.Collections;
import java.util.Map;

/**
 * Registration and config sync with the TV Player Manager plugin.
 *
 * <ul>
 *   <li>First launch: {@code POST /register} creates the device; the token and the 6-digit key are stored.</li>
 *   <li>Reinstall (app data gone, MAC already registered): the plugin answers 409 and the user types
 *       the device key shown on the website/admin; no new device is created.</li>
 *   <li>Every sync: {@code GET /config} with the token. A 401 means the token was replaced (another
 *       install of the same MAC); with a stored key the app re-registers once, else it asks for the key.</li>
 *   <li>No answer (network, 5xx, 429): the last good config is used within the offline grace period.</li>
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
    }

    public interface Api {
        Reply register(String mac, String appVersion, String deviceKey) throws IOException;

        Reply config(String token, String appVersion) throws IOException;
    }

    /** Credentials must be kept in encrypted storage by the implementation. */
    public interface Storage {
        String token();

        String deviceKey();

        void saveCredentials(String token, String deviceKey);

        void clearToken();

        Snapshot snapshot();

        void saveSnapshot(Snapshot snapshot);

        boolean needsKey();

        void setNeedsKey(boolean needsKey);
    }

    /** Why the device-key form shows a message. */
    public enum KeyProblem { NONE, WRONG_KEY, LOCKED, INVALID_FORMAT, NO_CONNECTION }

    public static final class Result {
        public final DeviceState.Decision decision;
        public final KeyProblem keyProblem;
        /** Seconds to wait when the plugin locked the MAC (429), else 0. */
        public final long retryAfterSeconds;

        Result(DeviceState.Decision decision, KeyProblem keyProblem, long retryAfterSeconds) {
            this.decision = decision;
            this.keyProblem = keyProblem;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }

    private final Api api;
    private final Storage storage;

    public ManagedSync(Api api, Storage storage) {
        this.api = api;
        this.storage = storage;
    }

    /** Decision from storage only, before any network call (app start). */
    public DeviceState.Decision cached(long nowMs) {
        if (storage.token() == null && storage.needsKey()) return DeviceState.enterKey();
        return DeviceState.decide(storage.snapshot(), false, nowMs);
    }

    /** Registers when needed, then fetches the config. */
    public Result sync(String mac, String appVersion, long nowMs) {
        if (storage.token() == null) {
            if (storage.needsKey() && storage.deviceKey() == null) return new Result(DeviceState.enterKey(), KeyProblem.NONE, 0);
            Result registered = register(mac, appVersion, storage.deviceKey(), nowMs);
            if (registered != null) return registered;
        }
        return fetchConfig(mac, appVersion, nowMs, true);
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

    private static long retryAfter(Reply reply) {
        Object data = reply.body.get("data");
        if (data instanceof Map) {
            Object seconds = ((Map<?, ?>) data).get("retry_after");
            if (seconds instanceof Number) return ((Number) seconds).longValue();
        }
        return 3600;
    }
}
