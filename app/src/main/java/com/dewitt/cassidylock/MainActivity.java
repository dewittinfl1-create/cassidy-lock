package com.dewitt.cassidylock;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.switchmaterial.SwitchMaterial;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

/**
 * Admin home + first-run onboarding. Opening Cassidy Lock itself requires
 * the self-created app password (GateActivity) — the launcher entry never
 * drops straight into settings.
 *
 * Onboarding order matters on Android 13+: because the app is sideloaded,
 * Usage Access and "draw over other apps" are RESTRICTED settings — the
 * user must first open App Info → ⋮ → "Allow restricted settings", or the
 * grants silently won't stick. That step is explained up front here.
 */
public class MainActivity extends AppCompatActivity {

    private boolean adminAuthed = false;
    private boolean gateInFlight = false;
    private ActivityResultLauncher<Intent> gateLauncher;

    private TextView statusText;
    // MUST be SwitchMaterial, not android.widget.Switch: the layout view is a
    // SwitchMaterial (SwitchCompat family, extends CompoundButton — NOT
    // android.widget.Switch). Casting it to android.widget.Switch was the v1
    // launch crash (ClassCastException in onCreate, before the gate).
    private SwitchMaterial protectionSwitch;
    private Button btnNewApps;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        StartupTrace.mark(this, "MAIN_00 launcher activity created");
        // Complementary diagnostic: if the previous process died in a way
        // the crash handler missed, the system exit info may still know.
        CrashReporter.captureExitInfo(this);
        // If the previous run died with an uncaught exception, show the saved
        // crash report instead of the main UI (the report screen clears it
        // and hands control back here). This also breaks any crash loop.
        if (CrashReporter.hasCrash(this)) {
            startActivity(new Intent(this, CrashActivity.class));
            finish();
            return;
        }
        StartupTrace.mark(this, "MAIN_01 crash check passed");
        if (BuildConfig.PERSONAL_EDITION) {
            try {
                Prefs.seedPersonalDefaults(this);
            } catch (Exception ignored) {
                // Pre-seeding is a convenience; it must never block launch.
            }
        }
        StartupTrace.mark(this, "MAIN_02 pre-seed done");
        setContentView(R.layout.activity_main);
        SystemBarInsets.applyToContentRoot(this);
        StartupTrace.mark(this, "MAIN_03 main layout inflated");

        gateLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    gateInFlight = false;
                    if (result.getResultCode() == RESULT_OK) {
                        // v1.2: a successful gate entry starts the app-self
                        // re-lock timer's session (AppGate) — Cassidy Lock
                        // itself now re-locks after the background timeout.
                        AppGate.recordAuthenticated(this);
                        adminAuthed = true;
                        refreshStatus();
                    } else {
                        finish();
                    }
                });

        statusText = findViewById(R.id.statusText);
        protectionSwitch = findViewById(R.id.switchProtection);

        Button btnAppInfo = findViewById(R.id.btnAppInfo);
        Button btnUsage = findViewById(R.id.btnUsage);
        Button btnOverlay = findViewById(R.id.btnOverlay);
        Button btnApps = findViewById(R.id.btnApps);
        Button btnSettings = findViewById(R.id.btnSettings);
        Button btnPause = findViewById(R.id.btnPause);
        Button btnLockNow = findViewById(R.id.btnLockNow);
        btnNewApps = findViewById(R.id.btnNewApps);

        // v1.3.0 "Lock all now" (Dot's Lock Now): locks every protected
        // app in this process and invalidates the admin gate too, then
        // pokes the watcher to re-gate whatever is in the foreground.
        btnLockNow.setOnClickListener(v -> {
            // v1.3.1 (Dot Round 7 §3): Lock-all-now also overrides an
            // active trust profile for 15 minutes — otherwise "lock
            // all" under trust would lock nothing.
            Profiles.noteLockAllNow(this);
            Session.lock();
            AppGate.invalidate(this);
            HistoryLog.record(this, HistoryLog.LOCK_ALL, "", "main screen");
            try {
                Intent poke = new Intent(this, LockWatchService.class);
                poke.setAction(LockWatchService.ACTION_LOCK_NOW);
                startService(poke);
            } catch (Exception ignored) {
            }
            Toast.makeText(this, "Everything is locked — trusted places are overridden "
                    + "for 15 minutes.", Toast.LENGTH_SHORT).show();
        });

        btnNewApps.setOnClickListener(v ->
                startActivity(new Intent(this, NewAppsActivity.class)));

        btnAppInfo.setOnClickListener(v -> {
            Toast.makeText(this,
                    "In App info, tap the ⋮ menu (top right) and choose \"Allow restricted settings\" — "
                            + "Android requires this for sideloaded apps before the next two switches will stick.",
                    Toast.LENGTH_LONG).show();
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        });

        btnUsage.setOnClickListener(v -> {
            Toast.makeText(this,
                    "Find Cassidy Lock in this list and turn on usage access — that's how it knows which app is on screen.",
                    Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
        });

        btnOverlay.setOnClickListener(v -> {
            Toast.makeText(this,
                    "Allow Cassidy Lock to appear on top — that's what lets the lock screen launch over a locked app.",
                    Toast.LENGTH_LONG).show();
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        });

        btnApps.setOnClickListener(v ->
                startActivity(new Intent(this, AppListActivity.class)));

        btnSettings.setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));

        btnPause.setOnClickListener(v -> {
            Prefs.pauseProtection(this, 30);
            // v1.2.1 (Dot Round 4): pausing invalidates any authentication
            // request still in flight, so a lock-screen prompt that
            // completes during the pause cannot bank an unlock.
            Session.cancelAllPending();
            if (Prefs.protectionEnabled(this)) {
                // Let the running watcher refresh its notification.
                try {
                    Intent pause = new Intent(this, LockWatchService.class);
                    pause.setAction(LockWatchService.ACTION_PAUSE);
                    startService(pause);
                } catch (Exception ignored) {
                    // The pause itself is already recorded in Prefs; a failed
                    // notification refresh must never crash the admin UI.
                }
            }
            Toast.makeText(this, "Protection paused for 30 minutes.", Toast.LENGTH_SHORT).show();
            refreshStatus();
        });

        protectionSwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
                onProtectionToggled(isChecked));

        // The gate session may already be valid (authenticated, then the
        // app was only briefly backgrounded) — don't demand the password
        // again inside the timeout window.
        adminAuthed = AppGate.isAuthenticated(this);
        if (!PasswordManager.hasPassword(this)) {
            launchGate(GateActivity.MODE_SETUP);
        } else if (!adminAuthed) {
            launchGate(GateActivity.MODE_VERIFY);
        }
        StartupTrace.mark(this, "MAIN_04 gate launched");
    }

    private void launchGate(String mode) {
        if (gateInFlight) return;
        gateInFlight = true;
        gateLauncher.launch(new Intent(this, GateActivity.class)
                .putExtra(GateActivity.EXTRA_MODE, mode));
    }

    @Override
    protected void onResume() {
        super.onResume();
        // v1.2 re-lock: if the gate session expired while the app was in
        // the background (AppGate evaluated it at the foreground
        // transition), demand the password again before showing admin.
        if (PasswordManager.hasPassword(this) && !AppGate.isAuthenticated(this)) {
            adminAuthed = false;
            launchGate(GateActivity.MODE_VERIFY);
            return;
        }
        if (adminAuthed) {
            refreshStatus();
        }
    }

    private void onProtectionToggled(boolean isChecked) {
        if (!adminAuthed) return;
        if (isChecked && (!PasswordManager.hasPassword(this)
                || !Prefs.passwordTestPassed(this))) {
            // Guardrail: protection can never be enabled until the password
            // has been created AND successfully test-entered.
            Toast.makeText(this,
                    "First create your Cassidy Lock password and enter it once to prove it works.",
                    Toast.LENGTH_LONG).show();
            protectionSwitch.setChecked(false);
            launchGate(GateActivity.MODE_SETUP);
            return;
        }
        Prefs.setProtectionEnabled(this, isChecked);
        if (isChecked) {
            Prefs.clearPause(this);
            startWatcher();
        } else {
            stopService(new Intent(this, LockWatchService.class));
            Session.lock();
        }
        refreshStatus();
    }

    private void startWatcher() {
        // Starting a specialUse foreground service can throw on some builds
        // (type/property enforcement, background-start rules). Fail soft:
        // protection stays marked on and the watcher can be started again
        // from onboarding — the admin UI must never crash here.
        try {
            Intent intent = new Intent(this, LockWatchService.class);
            ContextCompat.startForegroundService(this, intent);
        } catch (Exception e) {
            Toast.makeText(this,
                    "Couldn't start the protection watcher (" + e.getClass().getSimpleName()
                            + "). Protection is still set to ON — reopen Cassidy Lock to retry.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void refreshStatus() {
        // v1.3.0: pending new-app decisions surface here too, so the
        // prompt isn't lost if the install notification was missed.
        if (btnNewApps != null) {
            int pending = Prefs.pendingNewApps(this).size();
            if (pending > 0) {
                btnNewApps.setVisibility(android.view.View.VISIBLE);
                btnNewApps.setText("New apps to review (" + pending + ")");
            } else {
                btnNewApps.setVisibility(android.view.View.GONE);
            }
        }
        boolean usage = hasUsageAccess();
        boolean overlay = Settings.canDrawOverlays(this);
        int protectedCount = Prefs.protectedApps(this).size();
        boolean on = Prefs.protectionEnabled(this);
        boolean passwordReady = PasswordManager.hasPassword(this)
                && Prefs.passwordTestPassed(this);
        long pauseMs = Prefs.pauseRemainingMs(this);

        StringBuilder sb = new StringBuilder();
        sb.append(passwordReady ? "✓ App password: created and tested"
                : "✗ App password: not set up yet").append("\n");
        sb.append(usage ? "✓ Usage Access: allowed" : "✗ Usage Access: not yet allowed").append("\n");
        sb.append(overlay ? "✓ Appear on top: allowed" : "✗ Appear on top: not yet allowed").append("\n");
        sb.append("✓ Apps protected: ").append(protectedCount).append("\n");
        if (pauseMs > 0) {
            sb.append("• Protection: PAUSED (").append(Math.max(1, pauseMs / 60000)).append(" min left)");
        } else if (on) {
            // Distinguish "protection requested" from "watcher actually
            // running": the watcher heartbeats while it polls. v1.2 (Dot
            // Round 2 qualification ii): freshness is judged on the
            // MONOTONIC stamp from the CURRENT boot — a wall-clock stamp
            // could be gamed, a previous boot's stamp is meaningless, a
            // stopped watcher clears its stamp, and a dead watcher's stamp
            // ages out for real.
            long hbElapsed = Prefs.watcherHeartbeatElapsed(this);
            boolean sameBoot = Prefs.watcherHeartbeatBoot(this) == Prefs.bootCount(this);
            long ageMs = (hbElapsed <= 0 || !sameBoot)
                    ? Long.MAX_VALUE
                    : SystemClock.elapsedRealtime() - hbElapsed;
            if (ageMs <= 15_000) {
                sb.append("✓ Protection: ON — watcher running");
            } else {
                sb.append("⚠ Protection: ON, but the watcher is not confirmed running. "
                        + "Toggle protection off and on to restart it.");
            }
        } else {
            sb.append("• Protection: off");
        }
        statusText.setText(sb.toString());

        protectionSwitch.setOnCheckedChangeListener(null);
        protectionSwitch.setChecked(on);
        protectionSwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
                onProtectionToggled(isChecked));
    }

    private boolean hasUsageAccess() {
        AppOpsManager ops = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
        if (ops == null) return false;
        int mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(), getPackageName());
        return mode == AppOpsManager.MODE_ALLOWED;
    }
}
