package org.tvshell.iptvnator.backend.managed;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * The MAC-style device ID shown on the TV and typed on the website: {@code AA:BB:CC:DD:EE:FF}.
 *
 * Android 6+ hides the real MAC, so the ID is derived from {@code Settings.Secure.ANDROID_ID}
 * (stable across reinstalls for the same signing key; changes after a factory reset). The value
 * is a hash, so the Android ID itself never leaves the device.
 */
public final class DeviceId {

    /** Emulators and some old builds share this Android ID; it is not unique. */
    static final String BROKEN_ANDROID_ID = "9774d56d682e549c";

    private DeviceId() {}

    /** True when the Android ID can identify this device. */
    public static boolean usable(String androidId) {
        if (androidId == null) return false;
        String id = androidId.trim().toLowerCase(Locale.ROOT);
        return !id.isEmpty() && !id.equals(BROKEN_ANDROID_ID) && !id.matches("0+");
    }

    /**
     * Six bytes of SHA-256 over a fixed prefix and the seed, formatted as a MAC. The first byte
     * is marked unicast and locally administered (like a randomised Wi-Fi MAC), which also keeps
     * the result away from 00:00:00:00:00:00 and FF:FF:FF:FF:FF:FF, both refused by the plugin.
     */
    public static String fromSeed(String seed) {
        if (seed == null || seed.trim().isEmpty()) throw new IllegalArgumentException("empty seed");
        byte[] hash = sha256("tvpm-device-v1:" + seed.trim().toLowerCase(Locale.ROOT));
        StringBuilder mac = new StringBuilder(17);
        for (int i = 0; i < 6; i++) {
            int b = hash[i] & 0xff;
            if (i == 0) b = (b & 0xfc) | 0x02;
            if (i > 0) mac.append(':');
            mac.append(String.format(Locale.ROOT, "%02X", b));
        }
        return mac.toString();
    }

    /** True for the format the plugin accepts. */
    public static boolean valid(String mac) {
        return mac != null && mac.matches("[0-9A-F]{2}(:[0-9A-F]{2}){5}")
            && !mac.equals("00:00:00:00:00:00") && !mac.equals("FF:FF:FF:FF:FF:FF");
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
