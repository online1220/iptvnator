package org.tvshell.iptvnator.backend.managed;

/**
 * Decides what the TV shows, from the last good config and whether the server was reached.
 * The server is the authority; the app only applies the status it received, and keeps the last
 * good config for {@link #OFFLINE_GRACE_MS} after the last successful sync.
 */
public final class DeviceState {

    public static final long DAY_MS = 24L * 60 * 60 * 1000;
    public static final long OFFLINE_GRACE_MS = 7 * DAY_MS;
    /** A device clock this far behind the last sync is treated as tampered with, not as "just synced". */
    static final long CLOCK_BACK_TOLERANCE_MS = 10L * 60 * 1000;

    public enum Screen {
        /** Trial or active: the web app runs with the synced playlists. */
        PLAY,
        /** Trial or paid period over: Activation screen only. */
        EXPIRED,
        /** Blocked by the admin: Activation screen only. */
        BLOCKED,
        /** Never synced, or offline longer than the grace period: "connect to the internet". */
        OFFLINE,
        /** The MAC is registered but this install has no token: ask for the device key. */
        ENTER_KEY
    }

    public static final class Decision {
        public final Screen screen;
        /** trial | active | expired | blocked, or "" when unknown. */
        public final String status;
        /** Whole days left in the trial or paid period (rounded up); -1 for lifetime or unknown. */
        public final long daysLeft;
        /** End of the trial or paid period (server clock), 0 when unknown or lifetime. */
        public final long endsAtMs;
        public final boolean lifetime;
        /** True when this decision is based on a stored config because the server was not reached. */
        public final boolean offline;
        /** End of the offline grace period (device clock); 0 when online. */
        public final long graceEndsAtMs;

        Decision(Screen screen, String status, long daysLeft, long endsAtMs, boolean lifetime, boolean offline, long graceEndsAtMs) {
            this.screen = screen;
            this.status = status;
            this.daysLeft = daysLeft;
            this.endsAtMs = endsAtMs;
            this.lifetime = lifetime;
            this.offline = offline;
            this.graceEndsAtMs = graceEndsAtMs;
        }

        @Override
        public String toString() {
            return screen + "/" + status + (offline ? "/offline" : "") + (daysLeft >= 0 ? "/" + daysLeft + "d" : "");
        }
    }

    private DeviceState() {}

    public static Decision enterKey() {
        return new Decision(Screen.ENTER_KEY, "", -1, 0, false, false, 0);
    }

    /**
     * @param last   the last good config, or null if the device never synced
     * @param online true when {@code last} was received just now; false when the server could not be reached
     * @param nowMs  device clock
     */
    public static Decision decide(Snapshot last, boolean online, long nowMs) {
        if (last == null) return new Decision(Screen.OFFLINE, "", -1, 0, false, !online, 0);

        long graceEnds = 0;
        if (!online) {
            long age = nowMs - last.syncedAtMs;
            graceEnds = last.syncedAtMs + OFFLINE_GRACE_MS;
            if (age > OFFLINE_GRACE_MS || age < -CLOCK_BACK_TOLERANCE_MS) {
                return new Decision(Screen.OFFLINE, last.status, -1, 0, false, true, graceEnds);
            }
        }

        if ("blocked".equals(last.status)) {
            return new Decision(Screen.BLOCKED, "blocked", -1, 0, false, !online, graceEnds);
        }

        // Re-check the period against the server's clock: while offline a trial can run out.
        long serverNow = nowMs + last.clockSkewMs();
        boolean active = "active".equals(last.status);
        boolean trial = "trial".equals(last.status);
        long ends = active ? last.expiresAtMs : last.trialEndsAtMs;
        boolean lifetime = active && last.lifetime;
        boolean running = lifetime || ((active || trial) && ends > serverNow);
        if (!running) {
            return new Decision(Screen.EXPIRED, "expired", 0, ends, false, !online, graceEnds);
        }
        long daysLeft = lifetime ? -1 : (ends - serverNow + DAY_MS - 1) / DAY_MS;
        return new Decision(Screen.PLAY, active ? "active" : "trial", daysLeft, lifetime ? 0 : ends, lifetime, !online, graceEnds);
    }
}
