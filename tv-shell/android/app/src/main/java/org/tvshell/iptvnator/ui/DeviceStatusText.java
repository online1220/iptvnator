package org.tvshell.iptvnator.ui;

import android.content.Context;

import org.tvshell.iptvnator.R;
import org.tvshell.iptvnator.backend.managed.DeviceState;

import java.text.DateFormat;
import java.util.Date;

/** Status and days-left wording shared by the Activation screen and Settings. */
final class DeviceStatusText {

    private DeviceStatusText() {}

    /** Trial, Active, Active (lifetime), Expired, Blocked, or Not activated yet. */
    static String status(Context c, DeviceState.Decision d) {
        switch (d.status) {
            case "trial": return c.getString(R.string.status_trial);
            case "active": return c.getString(d.lifetime ? R.string.status_active_lifetime : R.string.status_active);
            case "expired": return c.getString(R.string.status_expired);
            case "blocked": return c.getString(R.string.status_blocked);
            default: return c.getString(R.string.status_unknown);
        }
    }

    /** "5 days", "Unlimited" for lifetime, "0 days" when over, "–" when unknown or blocked. */
    static String daysLeft(Context c, DeviceState.Decision d) {
        if ("active".equals(d.status) && d.lifetime) return c.getString(R.string.days_unlimited);
        if ("expired".equals(d.status)) return c.getResources().getQuantityString(R.plurals.days_count, 0, 0);
        if (d.daysLeft < 0 || !("trial".equals(d.status) || "active".equals(d.status))) return "–";
        int days = (int) Math.min(Integer.MAX_VALUE, d.daysLeft);
        return c.getResources().getQuantityString(R.plurals.days_count, days, days);
    }

    /** One line for a device that plays: "Trial: 5 days left", "Active until 3 Dec 2027 · 372 days left". */
    static String playing(Context c, DeviceState.Decision d) {
        if ("active".equals(d.status)) {
            if (d.lifetime) return c.getString(R.string.status_active_lifetime);
            int days = (int) Math.max(0, Math.min(Integer.MAX_VALUE, d.daysLeft));
            return c.getString(R.string.status_active_until, date(d.endsAtMs)) + " · "
                + c.getResources().getQuantityString(R.plurals.status_days_left, days, days);
        }
        int days = (int) Math.max(0, d.daysLeft);
        return c.getResources().getQuantityString(R.plurals.status_trial_days, days, days);
    }

    static String date(long ms) {
        return ms > 0 ? DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(ms)) : "–";
    }
}
