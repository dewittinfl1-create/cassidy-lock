package com.dewitt.cassidylock;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.switchmaterial.SwitchMaterial;

/**
 * Settings. Sections:
 *  - Unlocking: biometric master switch, the default lock method for
 *    apps without a per-app override, the unlock duration, the optional
 *    inactivity timeout (Dot's suggestion), and the screen-off rule.
 *  - Lock behavior (v1.3.0): instant shield, Recents cover, intruder
 *    selfie, hide notifications, ask about new apps, accessibility
 *    detection, profile place permissions — each with its grant button
 *    when a permission is involved.
 *  - Go-to rows: Security, Profiles, Exclusions, Selfies, History.
 *  - Cassidy Lock's own gate re-lock timeout (v1.2, unchanged).
 *  - Change the app password (unchanged).
 * Every control writes through immediately, matching the rest of the app.
 */
public class SettingsActivity extends AppCompatActivity {

    private SwitchMaterial selfieSwitch;
    private SwitchMaterial hideNotifSwitch;
    private SwitchMaterial a11ySwitch;
    private TextView a11yStatus;

    private ActivityResultLauncher<String> cameraPermissionLauncher;
    private ActivityResultLauncher<String[]> profilePermissionsLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        SystemBarInsets.applyToContentRoot(this);

        cameraPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> {
                    if (!granted) {
                        Prefs.setSelfieEnabled(this, false);
                        selfieSwitch.setChecked(false);
                        Toast.makeText(this,
                                "Camera permission is needed for intruder selfies — the option is off.",
                                Toast.LENGTH_LONG).show();
                    }
                });
        profilePermissionsLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(),
                result -> { /* place matching degrades gracefully either way */ });

        // ---- Unlocking ----
        // (No separate biometric master switch: whether biometrics are
        // used is exactly what the lock-method choice below decides —
        // "Password only" is biometrics off, per app or by default.)
        RadioGroup methodGroup = findViewById(R.id.groupDefaultMethod);
        methodGroup.check(methodRadioId(Prefs.defaultLockMethod(this)));
        methodGroup.setOnCheckedChangeListener((group, checkedId) ->
                Prefs.setDefaultLockMethod(this, methodFromRadioId(checkedId)));

        RadioGroup durationGroup = findViewById(R.id.groupUnlockDuration);
        durationGroup.check(durationRadioId(Prefs.unlockDuration(this)));
        durationGroup.setOnCheckedChangeListener((group, checkedId) ->
                Prefs.setUnlockDuration(this, durationFromRadioId(checkedId)));

        RadioGroup inactivityGroup = findViewById(R.id.groupInactivity);
        inactivityGroup.check(inactivityRadioId(Prefs.inactivityMinutes(this)));
        inactivityGroup.setOnCheckedChangeListener((group, checkedId) ->
                Prefs.setInactivityMinutes(this, inactivityFromRadioId(checkedId)));

        SwitchMaterial screenOff = findViewById(R.id.switchScreenOff);
        screenOff.setChecked(Prefs.lockOnScreenOff(this));
        screenOff.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Prefs.setLockOnScreenOff(this, isChecked);
            if (!isChecked) {
                // Turning the rule off means the current unlock posture is the user's choice;
                // nothing else to do — the watcher simply won't re-lock at screen off.
            }
        });

        // ---- Lock behavior (v1.3.0) ----
        SwitchMaterial shieldSwitch = findViewById(R.id.switchShield);
        shieldSwitch.setChecked(Prefs.shieldEnabled(this));
        shieldSwitch.setOnCheckedChangeListener((bv, checked) ->
                Prefs.setShieldEnabled(this, checked));

        SwitchMaterial recentsSwitch = findViewById(R.id.switchRecentsCover);
        recentsSwitch.setChecked(Prefs.recentsCoverEnabled(this));
        recentsSwitch.setOnCheckedChangeListener((bv, checked) ->
                Prefs.setRecentsCoverEnabled(this, checked));

        selfieSwitch = findViewById(R.id.switchSelfie);
        selfieSwitch.setChecked(Prefs.selfieEnabled(this));
        selfieSwitch.setOnCheckedChangeListener((bv, checked) -> {
            if (checked && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA);
            }
            Prefs.setSelfieEnabled(this, checked);
        });

        hideNotifSwitch = findViewById(R.id.switchHideNotifications);
        hideNotifSwitch.setChecked(Prefs.hideNotifications(this));
        hideNotifSwitch.setOnCheckedChangeListener((bv, checked) -> {
            Prefs.setHideNotifications(this, checked);
            // v1.3.6: keep any private placeholders in line with the
            // parent toggle — off removes them from the shade, on
            // raises them for anything already held.
            NotificationGuardService.syncAllPlaceholders(this);
            // v1.3.2 (C02 / NOTIF-01): turning the feature OFF must not
            // strand notifications it is still holding — point the
            // owner at the authenticated release/manage path in
            // Security, where held items can be returned or deleted.
            if (!checked) {
                int held = NotificationGuardService.heldCount(this);
                if (held > 0) {
                    Toast.makeText(this, "Notification holding is off, but " + held
                            + " notification(s) are still held. Return or delete them "
                            + "in Security → Notifications.", Toast.LENGTH_LONG).show();
                }
            }
        });
        findViewById(R.id.btnNotifAccessSettings).setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(this, "Couldn't open notification access settings.",
                        Toast.LENGTH_LONG).show();
            }
        });

        SwitchMaterial placeholderSwitch = findViewById(R.id.switchShowPlaceholder);
        placeholderSwitch.setChecked(Prefs.showNotificationPlaceholder(this));
        placeholderSwitch.setOnCheckedChangeListener((bv, checked) -> {
            Prefs.setShowNotificationPlaceholder(this, checked);
            // v1.3.6: apply the choice to the shade right away — off
            // removes any placeholders currently up; on raises them for
            // anything already held.
            NotificationGuardService.syncAllPlaceholders(this);
        });

        SwitchMaterial newAppsSwitch = findViewById(R.id.switchNewApps);
        newAppsSwitch.setChecked(Prefs.lockNewAppsEnabled(this));
        newAppsSwitch.setOnCheckedChangeListener((bv, checked) ->
                Prefs.setLockNewAppsEnabled(this, checked));

        a11ySwitch = findViewById(R.id.switchA11y);
        a11yStatus = findViewById(R.id.a11yStatus);
        a11ySwitch.setChecked(Prefs.a11yDetectionEnabled(this));
        a11ySwitch.setOnCheckedChangeListener((bv, checked) -> {
            Prefs.setA11yDetectionEnabled(this, checked);
            refreshA11yStatus();
        });
        findViewById(R.id.btnA11ySettings).setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(this, "Couldn't open accessibility settings.",
                        Toast.LENGTH_LONG).show();
            }
        });

        findViewById(R.id.btnProfilePermissions).setOnClickListener(v -> {
            java.util.List<String> perms = new java.util.ArrayList<>();
            if (Build.VERSION.SDK_INT >= 33) {
                perms.add(Manifest.permission.NEARBY_WIFI_DEVICES);
            }
            if (Build.VERSION.SDK_INT >= 31) {
                perms.add(Manifest.permission.BLUETOOTH_CONNECT);
            } else {
                perms.add(Manifest.permission.BLUETOOTH);
            }
            profilePermissionsLauncher.launch(perms.toArray(new String[0]));
            Toast.makeText(this,
                    "These let profiles notice your home Wi-Fi / car Bluetooth. "
                            + "Denying them just means place matching stays off.",
                    Toast.LENGTH_LONG).show();
        });

        // ---- Go-to rows ----
        findViewById(R.id.btnGoSecurity).setOnClickListener(v ->
                startActivity(new Intent(this, SecurityActivity.class)));
        findViewById(R.id.btnGoProfiles).setOnClickListener(v ->
                startActivity(new Intent(this, ProfilesActivity.class)));
        findViewById(R.id.btnGoExclusions).setOnClickListener(v -> {
            Intent intent = new Intent(this, AppListActivity.class);
            intent.putExtra(AppListActivity.EXTRA_MODE, AppListActivity.MODE_EXCLUDE);
            startActivity(intent);
        });
        findViewById(R.id.btnGoSelfies).setOnClickListener(v ->
                startActivity(new Intent(this, SelfiesActivity.class)));
        findViewById(R.id.btnGoHistory).setOnClickListener(v ->
                startActivity(new Intent(this, HistoryActivity.class)));

        // ---- App-self gate re-lock timeout (v1.2, unchanged) ----
        RadioGroup gateGroup = findViewById(R.id.radioGateTimeout);
        int timeout = Prefs.gateTimeoutMinutes(this);
        gateGroup.check(timeout == 0 ? R.id.radioGateImmediate
                : timeout == 1 ? R.id.radioGate1
                : timeout == 15 ? R.id.radioGate15
                : R.id.radioGate5);
        gateGroup.setOnCheckedChangeListener((group, checkedId) -> {
            int v = checkedId == R.id.radioGateImmediate ? 0
                    : checkedId == R.id.radioGate1 ? 1
                    : checkedId == R.id.radioGate15 ? 15
                    : 5;
            Prefs.setGateTimeoutMinutes(this, v);
        });

        // ---- Change the app password (unchanged) ----
        EditText oldPw = findViewById(R.id.oldPassword);
        EditText newPw = findViewById(R.id.newPassword);
        TextView error = findViewById(R.id.settingsError);
        Button change = findViewById(R.id.btnChangePassword);

        change.setOnClickListener(v -> {
            String oldValue = oldPw.getText().toString();
            String newValue = newPw.getText().toString();
            if (PasswordManager.throttleRemainingMs(this) > 0) {
                error.setText("Too many wrong tries. Wait a bit and try again.");
                return;
            }
            PasswordManager.VerifyResult result =
                    PasswordManager.verifyDetailed(this, oldValue);
            if (result == PasswordManager.VerifyResult.ERROR) {
                // Internal failure: distinct diagnostic, NOT a wrong try.
                error.setText("Something went wrong checking your password (internal error). "
                        + "That was not counted as a wrong try — please try again.");
                return;
            }
            if (result != PasswordManager.VerifyResult.MATCH) {
                PasswordManager.recordFailure(this);
                error.setText("Current password is wrong.");
                return;
            }
            PasswordManager.recordSuccess(this);
            if (newValue.length() < PasswordManager.MIN_LENGTH) {
                error.setText("New password must be at least "
                        + PasswordManager.MIN_LENGTH + " characters.");
                return;
            }
            boolean saved;
            try {
                saved = PasswordManager.setPassword(this, newValue);
            } catch (RuntimeException e) {
                error.setText("Something went wrong saving your new password (internal error). "
                        + "Your old password is still in place — please try again.");
                return;
            }
            if (!saved) {
                // v1.3.2 (C03 / DATA-02): the write itself failed —
                // never announce a change that didn't persist.
                error.setText("Your new password couldn't be saved (storage error). "
                        + "Your old password is still in place — please try again.");
                return;
            }
            // v1.3.1 (M02): credential replacement invalidates all
            // sessions and outstanding requests.
            Session.lock();
            oldPw.setText("");
            newPw.setText("");
            error.setText("");
            Toast.makeText(this, "Password changed.", Toast.LENGTH_SHORT).show();
        });

        refreshA11yStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // v1.2: if the app-self gate expired while this screen was in the
        // background, don't sit here unguarded — bounce to MainActivity,
        // which re-runs the gate.
        if (PasswordManager.hasPassword(this) && !AppGate.isAuthenticated(this)) {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            finish();
            return;
        }
        refreshA11yStatus();
    }

    private void refreshA11yStatus() {
        if (a11yStatus == null) return;
        boolean serviceOn = false;
        String flat = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (flat != null) {
            String needle = getPackageName() + "/" + DetectAccessibilityService.class.getName();
            String shortNeedle = getPackageName() + "/.DetectAccessibilityService";
            serviceOn = flat.contains(needle) || flat.contains(shortNeedle);
        }
        if (!Prefs.a11yDetectionEnabled(this)) {
            a11yStatus.setText("Off. When on, Cassidy Lock also notices a protected app "
                    + "the instant its window appears (faster than polling). It cannot read "
                    + "screen content — its system declaration forbids it.");
        } else if (serviceOn) {
            a11yStatus.setText("On, and the accessibility service is enabled in Android "
                    + "settings — instant detection is live.");
        } else {
            a11yStatus.setText("On here, but the service still needs enabling in Android "
                    + "Settings → Accessibility → Installed apps → Cassidy Lock detection.");
        }
        a11yStatus.setVisibility(View.VISIBLE);
    }

    // ---- radio mappings ----

    private int methodRadioId(int method) {
        switch (method) {
            case Prefs.METHOD_PASSWORD:
                return R.id.radioMethodPassword;
            case Prefs.METHOD_TWO_STEP:
                return R.id.radioMethodTwoStep;
            case Prefs.METHOD_BIOMETRIC:
            default:
                return R.id.radioMethodBiometric;
        }
    }

    private int methodFromRadioId(int id) {
        if (id == R.id.radioMethodPassword) return Prefs.METHOD_PASSWORD;
        if (id == R.id.radioMethodTwoStep) return Prefs.METHOD_TWO_STEP;
        return Prefs.METHOD_BIOMETRIC;
    }

    private int durationRadioId(int duration) {
        // Durations are raw minutes in Prefs (1 / 5 / 15), with the two
        // sentinels DURATION_IMMEDIATE (-1) and DURATION_SCREEN_OFF (0).
        switch (duration) {
            case 1:
                return R.id.radioDuration1;
            case 5:
                return R.id.radioDuration5;
            case 15:
                return R.id.radioDuration15;
            case Prefs.DURATION_IMMEDIATE:
                return R.id.radioDurationImmediate;
            case Prefs.DURATION_SCREEN_OFF:
            default:
                return R.id.radioDurationScreenOff;
        }
    }

    private int durationFromRadioId(int id) {
        if (id == R.id.radioDurationImmediate) return Prefs.DURATION_IMMEDIATE;
        if (id == R.id.radioDuration1) return 1;
        if (id == R.id.radioDuration5) return 5;
        if (id == R.id.radioDuration15) return 15;
        return Prefs.DURATION_SCREEN_OFF;
    }

    private int inactivityRadioId(int minutes) {
        switch (minutes) {
            case 5:
                return R.id.radioInactivity5;
            case 15:
                return R.id.radioInactivity15;
            case 30:
                return R.id.radioInactivity30;
            default:
                return R.id.radioInactivityOff;
        }
    }

    private int inactivityFromRadioId(int id) {
        if (id == R.id.radioInactivity5) return 5;
        if (id == R.id.radioInactivity15) return 15;
        if (id == R.id.radioInactivity30) return 30;
        return 0;
    }
}
