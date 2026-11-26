package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import org.tvshell.iptvnator.R;
import org.tvshell.iptvnator.backend.managed.DeviceState;
import org.tvshell.iptvnator.backend.managed.ManagedSync;
import org.tvshell.iptvnator.managed.ManagedDevice;

import java.text.DateFormat;
import java.util.Date;

/**
 * Activation screen: MAC-style ID, device key, website and status. It is the first screen when the
 * device is new, expired, blocked, offline too long, or needs its key after a reinstall, and it
 * can be opened from Settings to look up the MAC and key. Playlists are never shown here.
 */
public class ActivationActivity extends Activity {

    /** Opened from Settings to look up the MAC and key: never auto-continues, Back returns. */
    static final String EXTRA_INFO = "org.tvshell.iptvnator.ACTIVATION_INFO";
    /** Opened by the main screen after a sync decided the device may not play. */
    static final String EXTRA_REASON_SYNCED = "org.tvshell.iptvnator.ACTIVATION_SYNCED";

    private ManagedDevice device;
    private boolean infoMode;
    private boolean busy;
    private DeviceState.Decision decision;

    private TextView title;
    private TextView status;
    private TextView message;
    private TextView key;
    private View keyBox;
    private View enterKey;
    private EditText keyInput;
    private View progress;
    private Button primary;
    private Button check;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_activation);
        device = ManagedDevice.get(this);
        infoMode = getIntent().getBooleanExtra(EXTRA_INFO, false);

        title = findViewById(R.id.activation_title);
        status = findViewById(R.id.activation_status);
        message = findViewById(R.id.activation_message);
        key = findViewById(R.id.activation_key);
        keyBox = findViewById(R.id.activation_key_box);
        enterKey = findViewById(R.id.activation_enter_key);
        keyInput = findViewById(R.id.activation_key_input);
        progress = findViewById(R.id.activation_progress);
        primary = findViewById(R.id.activation_primary);
        check = findViewById(R.id.activation_check);
        ((TextView) findViewById(R.id.activation_mac)).setText(device.mac());
        ((TextView) findViewById(R.id.activation_website)).setText(ManagedDevice.website());

        check.setOnClickListener(v -> runSync());
        findViewById(R.id.activation_key_submit).setOnClickListener(v -> submitKey());
        keyInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE
                || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_UP)) {
                submitKey();
                return true;
            }
            return false;
        });

        render(device.cached(), ManagedSync.KeyProblem.NONE, 0);
        // A screen opened right after a sync already has a fresh decision.
        if (!getIntent().getBooleanExtra(EXTRA_REASON_SYNCED, false)) runSync();
    }

    private void runSync() {
        if (busy) return;
        setBusy(true);
        device.sync(result -> {
            setBusy(false);
            if (isFinishing() || isDestroyed()) return;
            render(result.decision, result.keyProblem, result.retryAfterSeconds);
            maybeContinue();
        });
    }

    private void submitKey() {
        if (busy) return;
        String typed = keyInput.getText().toString();
        setBusy(true);
        device.submitKey(typed, result -> {
            setBusy(false);
            if (isFinishing() || isDestroyed()) return;
            if (result.decision.screen != DeviceState.Screen.ENTER_KEY) keyInput.setText("");
            render(result.decision, result.keyProblem, result.retryAfterSeconds);
        });
    }

    /** A device that may play and already saw its MAC and key goes straight to the player. */
    private void maybeContinue() {
        if (!infoMode && decision != null && decision.screen == DeviceState.Screen.PLAY && device.welcomed()) startPlayer();
    }

    private void startPlayer() {
        device.setWelcomed();
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
    }

    private void setBusy(boolean value) {
        busy = value;
        progress.setVisibility(value ? View.VISIBLE : View.GONE);
        check.setEnabled(!value);
        primary.setEnabled(!value);
        findViewById(R.id.activation_key_submit).setEnabled(!value);
        if (value) status.setText(R.string.activation_checking);
    }

    private void render(DeviceState.Decision d, ManagedSync.KeyProblem problem, long retryAfterSeconds) {
        decision = d;
        String deviceKey = device.deviceKey();
        key.setText(deviceKey != null ? deviceKey : "––––––");
        keyBox.setVisibility(d.screen == DeviceState.Screen.ENTER_KEY ? View.GONE : View.VISIBLE);
        enterKey.setVisibility(d.screen == DeviceState.Screen.ENTER_KEY ? View.VISIBLE : View.GONE);
        primary.setVisibility(View.VISIBLE);
        check.setVisibility(View.VISIBLE);
        title.setText(R.string.activation_title);

        switch (d.screen) {
            case PLAY:
                status.setText(statusText(d));
                message.setText(d.offline
                    ? getString(R.string.activation_offline_grace, date(d.graceEndsAtMs))
                    : getString(R.string.activation_play_help, ManagedDevice.website()));
                primary.setText(infoMode ? R.string.done : R.string.activation_start);
                primary.setOnClickListener(v -> {
                    if (infoMode) finish();
                    else startPlayer();
                });
                primary.requestFocus();
                break;
            case EXPIRED:
                title.setText(R.string.activation_expired_title);
                status.setText(d.endsAtMs > 0 ? getString(R.string.activation_expired_on, date(d.endsAtMs)) : getString(R.string.status_expired));
                message.setText(getString(R.string.activation_expired_help, ManagedDevice.website()));
                showExitButton();
                check.requestFocus();
                break;
            case BLOCKED:
                title.setText(R.string.activation_blocked_title);
                status.setText(R.string.status_blocked);
                message.setText(getString(R.string.activation_blocked_help, ManagedDevice.website()));
                showExitButton();
                check.requestFocus();
                break;
            case OFFLINE:
                title.setText(R.string.activation_offline_title);
                status.setText(d.graceEndsAtMs > 0 ? getString(R.string.activation_offline_since, date(d.graceEndsAtMs - DeviceState.OFFLINE_GRACE_MS)) : "");
                message.setText(R.string.activation_offline_help);
                showExitButton();
                check.setText(R.string.retry);
                check.requestFocus();
                break;
            case ENTER_KEY:
                title.setText(R.string.activation_enter_key_title);
                status.setText(keyProblemText(problem, retryAfterSeconds));
                message.setText(getString(R.string.activation_enter_key_help, ManagedDevice.website()));
                primary.setVisibility(View.GONE);
                check.setVisibility(View.GONE);
                keyInput.requestFocus();
                break;
        }
        if (d.screen != DeviceState.Screen.OFFLINE) check.setText(R.string.activation_check_again);
    }

    private void showExitButton() {
        primary.setText(infoMode ? R.string.done : R.string.activation_exit);
        primary.setOnClickListener(v -> {
            if (infoMode) finish();
            else finishAffinity();
        });
    }

    private String statusText(DeviceState.Decision d) {
        if ("active".equals(d.status)) {
            return d.lifetime ? getString(R.string.status_active_lifetime) : getString(R.string.status_active_until, date(d.endsAtMs));
        }
        int days = (int) Math.max(0, d.daysLeft);
        return getResources().getQuantityString(R.plurals.status_trial_days, days, days);
    }

    private String keyProblemText(ManagedSync.KeyProblem problem, long retryAfterSeconds) {
        switch (problem) {
            case WRONG_KEY: return getString(R.string.activation_key_wrong);
            case INVALID_FORMAT: return getString(R.string.activation_key_format);
            case LOCKED: return getString(R.string.activation_key_locked, Math.max(1, (retryAfterSeconds + 59) / 60));
            case NO_CONNECTION: return getString(R.string.activation_key_offline);
            default: return "";
        }
    }

    private String date(long ms) {
        return ms > 0 ? DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(ms)) : "–";
    }

    @Override
    public void onBackPressed() {
        if (infoMode) super.onBackPressed();
        else finishAffinity(); // nothing to go back to: the player may not run
    }
}
