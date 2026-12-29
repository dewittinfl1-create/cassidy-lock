package com.dewitt.cassidylock;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** User choices: which apps are protected, and the session/lock settings. */
public final class Prefs {

    private static final String STORE = "prefs";
    private static final String KEY_PROTECTED = "protected_packages";
    private static final String KEY_LOCK_ON_SCREEN_OFF = "lock_on_screen_off";
    private static final String KEY_PROTECTION_ENABLED = "protection_enabled";
    private static final String KEY_PASSWORD_TESTED = "password_test_passed";
    private static final String KEY_PAUSED_UNTIL = "paused_until";
    private static final String KEY_SEEDED = "seeded_defaults_v1";
    private static final String KEY_WATCHER_HEARTBEAT = "watcher_heartbeat";
    private static final String KEY_WATCHER_HEARTBEAT_ELAPSED = "watcher_heartbeat_elapsed";
    private static final String KEY_WATCHER_HEARTBEAT_BOOT = "watcher_heartbeat_boot";
    private static final String KEY_WATCHER_INSTANCE = "watcher_instance";
    private static final String KEY_GATE_TIMEOUT = "gate_timeout_minutes";
    private static final String KEY_GATE_AUTH_ELAPSED = "gate_auth_elapsed";
    private static final String KEY_GATE_AUTH_BOOT = "gate_auth_boot";
    private static final String KEY_GATE_BG_ELAPSED = "gate_bg_elapsed";
    private static final String KEY_GATE_BG_BOOT = "gate_bg_boot";
    // ---- v1.3.0 parity keys ----
    private static final String KEY_APP_METHODS = "app_methods";
    private static final String KEY_DEFAULT_METHOD = "default_lock_method";
    private static final String KEY_UNLOCK_DURATION = "unlock_duration";
    private static final String KEY_EXCLUDED = "excluded_packages";
    private static final String KEY_SHIELD = "shield_enabled";
    private static final String KEY_RECENTS_COVER = "recents_cover";
    private static final String KEY_HIDE_NOTIFICATIONS = "hide_notifications";
    private static final String KEY_SHOW_PLACEHOLDER = "show_notification_placeholder";
    private static final String KEY_A11Y_DETECTION = "a11y_detection";
    private static final String KEY_INACTIVITY_MINUTES = "inactivity_minutes";
    private static final String KEY_LOCK_NEW_APPS = "lock_new_apps";
    private static final String KEY_PENDING_NEW_APPS = "pending_new_apps";
    private static final String KEY_SELFIE_ENABLED = "selfie_enabled";
    // (The v1.3.0/v1.3.1 KEY_RECOVERY_RESET_* prefs keys are gone in
    // v1.3.2: the reset authorization is an in-memory token now — see
    // the arming section at the bottom of this file.)

    /** The Muse app (Meta) — verified package name from its Google Play listing. */
    public static final String MUSE_PACKAGE = "com.facebook.aura";

    private Prefs() {}

    /**
     * Personal edition only: on first run, pre-seed Muse as a protected app
     * (Chris's #1 lockdown priority). Runs once; the user can un-toggle it in
     * the picker like any other app.
     */
    public static void seedPersonalDefaults(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.getBoolean(KEY_SEEDED, false)) return;
        try {
            ctx.getPackageManager().getPackageInfo(MUSE_PACKAGE, 0);
            setProtected(ctx, MUSE_PACKAGE, true);
        } catch (Exception ignored) {
            // Muse not installed on this device (NameNotFoundException), or
            // package enumeration hiccuped — either way, pre-seeding is a
            // first-run convenience and must never crash or block launch.
        }
        p.edit().putBoolean(KEY_SEEDED, true).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    public static Set<String> protectedApps(Context ctx) {
        Set<String> stored = prefs(ctx).getStringSet(KEY_PROTECTED, null);
        return stored == null ? new HashSet<>() : new HashSet<>(stored);
    }

    public static boolean isProtected(Context ctx, String pkg) {
        return protectedApps(ctx).contains(pkg);
    }

    public static void setProtected(Context ctx, String pkg, boolean protect) {
        Set<String> set = protectedApps(ctx);
        if (protect) {
            set.add(pkg);
        } else {
            set.remove(pkg);
            // v1.2: removing an app from the protected list kills its
            // per-app unlock session with the deselection — a stale
            // "unlocked" entry must not survive to greet the app if it
            // is re-protected later in the same screen-on period.
            Session.lockPackage(pkg);
        }
        prefs(ctx).edit().putStringSet(KEY_PROTECTED, set).apply();
        // v1.3.2 (C01): the protected set is a policy input — the
        // mutation advances the policy epoch and invalidates the
        // revision cache immediately (see Session.notePolicyMutation).
        // NOTE for all setters below: policy-input setters carry this
        // hook; non-input setters (gate timeout, feature toggles that
        // are not fingerprint inputs) deliberately do not.
        Session.notePolicyMutation(ctx);
    }

    /** Session rule: after a successful unlock, stay unlocked until the screen turns off. Default ON. */
    public static boolean lockOnScreenOff(Context ctx) {
        return prefs(ctx).getBoolean(KEY_LOCK_ON_SCREEN_OFF, true);
    }

    public static void setLockOnScreenOff(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_LOCK_ON_SCREEN_OFF, value).apply();
        Session.notePolicyMutation(ctx); // v1.3.2 (C01): policy input
    }

    public static boolean protectionEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PROTECTION_ENABLED, false);
    }

    public static void setProtectionEnabled(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_PROTECTION_ENABLED, value).apply();
        Session.notePolicyMutation(ctx); // v1.3.2 (C01): policy input
    }

    /**
     * True once the user has not only created the app password but also
     * successfully test-entered it. Protection cannot be switched on before
     * this — a mis-typed-at-setup password must never become a lockout.
     */
    public static boolean passwordTestPassed(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PASSWORD_TESTED, false);
    }

    public static void setPasswordTestPassed(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_PASSWORD_TESTED, value).apply();
    }

    // ---- Emergency pause ----

    /** Pause all locking for the given number of minutes (emergency escape hatch). */
    public static void pauseProtection(Context ctx, long minutes) {
        prefs(ctx).edit()
                .putLong(KEY_PAUSED_UNTIL, System.currentTimeMillis() + minutes * 60_000)
                .apply();
    }

    public static void clearPause(Context ctx) {
        prefs(ctx).edit().remove(KEY_PAUSED_UNTIL).apply();
    }

    public static long pauseRemainingMs(Context ctx) {
        long until = prefs(ctx).getLong(KEY_PAUSED_UNTIL, 0);
        return Math.max(0, until - System.currentTimeMillis());
    }

    public static boolean isPaused(Context ctx) {
        return pauseRemainingMs(ctx) > 0;
    }

    // ---- Watcher liveness heartbeat ----

    /**
     * Current boot count (Settings.Global.BOOT_COUNT, API 24+). Used to
     * detect that monotonic-clock readings (SystemClock.elapsedRealtime)
     * belong to a previous boot and must not be compared across a reboot.
     * Returns -1 if unreadable; -1 == -1 comparisons stay consistent.
     */
    public static int bootCount(Context ctx) {
        try {
            return Settings.Global.getInt(ctx.getContentResolver(),
                    Settings.Global.BOOT_COUNT, -1);
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * The running watcher stamps this periodically; the UI uses it to tell
     * "protection requested" apart from "watcher actually running".
     *
     * v1.2 (Dot Round 2 qualification): the stamp carries a MONOTONIC
     * timestamp (elapsedRealtime — wall-clock changes can't fake or expire
     * it), the boot count it belongs to, and the watcher INSTANCE that
     * wrote it. The service clears the stamp in onDestroy, so a stopped
     * watcher stops claiming to run immediately; an unexpected process
     * death leaves a stamp that ages out monotonically and can never be
     * revived by a later boot (boot count mismatch).
     */
    public static void stampWatcherHeartbeat(Context ctx, long instanceId) {
        prefs(ctx).edit()
                .putLong(KEY_WATCHER_HEARTBEAT, System.currentTimeMillis())
                .putLong(KEY_WATCHER_HEARTBEAT_ELAPSED, SystemClock.elapsedRealtime())
                .putInt(KEY_WATCHER_HEARTBEAT_BOOT, bootCount(ctx))
                .putLong(KEY_WATCHER_INSTANCE, instanceId)
                .apply();
    }

    /** Wall-clock stamp (kept for diagnostics; freshness decisions use the monotonic stamp). */
    public static long watcherHeartbeat(Context ctx) {
        return prefs(ctx).getLong(KEY_WATCHER_HEARTBEAT, 0);
    }

    /** Monotonic (elapsedRealtime) stamp of the last heartbeat; 0 if none. */
    public static long watcherHeartbeatElapsed(Context ctx) {
        return prefs(ctx).getLong(KEY_WATCHER_HEARTBEAT_ELAPSED, 0);
    }

    /** Boot count the last heartbeat belongs to; -2 if none recorded. */
    public static int watcherHeartbeatBoot(Context ctx) {
        return prefs(ctx).getInt(KEY_WATCHER_HEARTBEAT_BOOT, -2);
    }

    /** Instance id of the watcher that wrote the last heartbeat; 0 if none. */
    public static long watcherInstance(Context ctx) {
        return prefs(ctx).getLong(KEY_WATCHER_INSTANCE, 0);
    }

    /** Called by the watcher as it stops: a dead watcher must not leave a
     *  "running" claim behind. */
    public static void clearWatcherHeartbeat(Context ctx) {
        prefs(ctx).edit()
                .remove(KEY_WATCHER_HEARTBEAT)
                .remove(KEY_WATCHER_HEARTBEAT_ELAPSED)
                .remove(KEY_WATCHER_HEARTBEAT_BOOT)
                .remove(KEY_WATCHER_INSTANCE)
                .apply();
    }

    // ---- App-self gate (Cassidy Lock's own UI) re-lock timer ----

    /** Gate re-lock timeout options, in minutes. 0 means "immediately". */
    public static final int GATE_TIMEOUT_DEFAULT_MINUTES = 5;

    /** How long Cassidy Lock itself may sit in the background after a
     *  successful gate authentication before the password is required again.
     *  Default 5 minutes (Chris's number). 0 = re-lock immediately. */
    public static int gateTimeoutMinutes(Context ctx) {
        return prefs(ctx).getInt(KEY_GATE_TIMEOUT, GATE_TIMEOUT_DEFAULT_MINUTES);
    }

    public static void setGateTimeoutMinutes(Context ctx, int minutes) {
        prefs(ctx).edit().putInt(KEY_GATE_TIMEOUT, minutes).apply();
    }

    /** Record a successful gate authentication (monotonic time + boot). */
    public static void recordGateAuth(Context ctx) {
        prefs(ctx).edit()
                .putLong(KEY_GATE_AUTH_ELAPSED, SystemClock.elapsedRealtime())
                .putInt(KEY_GATE_AUTH_BOOT, bootCount(ctx))
                .remove(KEY_GATE_BG_ELAPSED)
                .remove(KEY_GATE_BG_BOOT)
                .apply();
    }

    public static long gateAuthElapsed(Context ctx) {
        return prefs(ctx).getLong(KEY_GATE_AUTH_ELAPSED, 0);
    }

    public static int gateAuthBoot(Context ctx) {
        return prefs(ctx).getInt(KEY_GATE_AUTH_BOOT, -2);
    }

    public static void clearGateAuth(Context ctx) {
        prefs(ctx).edit()
                .remove(KEY_GATE_AUTH_ELAPSED)
                .remove(KEY_GATE_AUTH_BOOT)
                .remove(KEY_GATE_BG_ELAPSED)
                .remove(KEY_GATE_BG_BOOT)
                .apply();
    }

    /** Record the moment the whole app went to the background. */
    public static void recordGateBackground(Context ctx) {
        prefs(ctx).edit()
                .putLong(KEY_GATE_BG_ELAPSED, SystemClock.elapsedRealtime())
                .putInt(KEY_GATE_BG_BOOT, bootCount(ctx))
                .apply();
    }

    public static long gateBackgroundElapsed(Context ctx) {
        return prefs(ctx).getLong(KEY_GATE_BG_ELAPSED, 0);
    }

    public static int gateBackgroundBoot(Context ctx) {
        return prefs(ctx).getInt(KEY_GATE_BG_BOOT, -2);
    }

    public static void clearGateBackground(Context ctx) {
        prefs(ctx).edit()
                .remove(KEY_GATE_BG_ELAPSED)
                .remove(KEY_GATE_BG_BOOT)
                .apply();
    }

    // ---- v1.3.0: per-app lock methods ----

    /** Unlock with fingerprint/face only — no password path on the lock screen. */
    public static final int METHOD_BIOMETRIC = 0;
    /** Unlock with the app password only — no biometric prompt. */
    public static final int METHOD_PASSWORD = 1;
    /** Two-step: fingerprint/face first, then the app password. */
    public static final int METHOD_TWO_STEP = 2;

    /** The lock method used for protected apps without a per-app override. */
    public static int defaultLockMethod(Context ctx) {
        return prefs(ctx).getInt(KEY_DEFAULT_METHOD, METHOD_BIOMETRIC);
    }

    public static void setDefaultLockMethod(Context ctx, int method) {
        prefs(ctx).edit().putInt(KEY_DEFAULT_METHOD, method).apply();
        Session.notePolicyMutation(ctx); // v1.3.2 (C01): policy input
    }

    /** Effective lock method for one package: its override if set, else the default. */
    public static int lockMethod(Context ctx, String pkg) {
        if (pkg != null) {
            for (String entry : prefs(ctx).getStringSet(KEY_APP_METHODS, new HashSet<>())) {
                int sep = entry.lastIndexOf('|');
                if (sep > 0 && entry.substring(0, sep).equals(pkg)) {
                    try {
                        return Integer.parseInt(entry.substring(sep + 1));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return defaultLockMethod(ctx);
    }

    /** Set (or clear, with null) one package's lock-method override. */
    public static void setLockMethod(Context ctx, String pkg, Integer method) {
        Set<String> set = new HashSet<>(prefs(ctx).getStringSet(KEY_APP_METHODS, new HashSet<>()));
        set.removeIf(e -> e.startsWith(pkg + "|"));
        if (method != null) {
            set.add(pkg + "|" + method);
        }
        prefs(ctx).edit().putStringSet(KEY_APP_METHODS, set).apply();
        Session.notePolicyMutation(ctx); // v1.3.2 (C01): policy input
    }

    /** Raw per-app method override entries ("pkg|method"), for backup/restore. */
    public static java.util.Set<String> appMethodOverrides(Context ctx) {
        return new HashSet<>(prefs(ctx).getStringSet(KEY_APP_METHODS, new HashSet<>()));
    }

    public static void setAppMethodOverrides(Context ctx, java.util.Set<String> entries) {
        prefs(ctx).edit().putStringSet(KEY_APP_METHODS, new HashSet<>(entries)).apply();
        Session.notePolicyMutation(ctx); // v1.3.2 (C01): policy input
    }

    public static String lockMethodName(int method) {
        switch (method) {
            case METHOD_PASSWORD: return "Password only";
            case METHOD_TWO_STEP: return "Fingerprint/face + password";
            // v1.3.2 (Dot Round 9 fallback ruling): the biometric
            // method accepts EITHER the biometric OR the app password
            // (the owner's explicit, standing choice) — its name must
            // say so. "Fingerprint/face only" was misleading and is
            // retired. Two-step is the both-factors method and never
            // degrades into either single factor (AUTH-01).
            default: return "Biometric (password fallback)";
        }
    }

    // ---- v1.3.0: unlock duration ----

    /** Duration sentinel: the unlock dies the moment the app leaves the foreground. */
    public static final int DURATION_IMMEDIATE = -1;
    /** Duration sentinel: the unlock lasts until the screen turns off (the v1 rule). */
    public static final int DURATION_SCREEN_OFF = 0;

    /**
     * How long one app's unlock lasts: DURATION_IMMEDIATE (-1),
     * DURATION_SCREEN_OFF (0, default — the v1/v1.2 rule), or a number of
     * minutes (1 / 5 / 15). The screen-off re-lock (when enabled) still
     * applies on top of a minutes duration.
     */
    public static int unlockDuration(Context ctx) {
        return prefs(ctx).getInt(KEY_UNLOCK_DURATION, DURATION_SCREEN_OFF);
    }

    public static void setUnlockDuration(Context ctx, int duration) {
        prefs(ctx).edit().putInt(KEY_UNLOCK_DURATION, duration).apply();
        Session.notePolicyMutation(ctx); // v1.3.2 (C01): policy input
    }

    /** Human description of the current duration policy, for lock-screen copy. */
    public static String unlockDurationHint(Context ctx) {
        int d = unlockDuration(ctx);
        if (d == DURATION_IMMEDIATE) return "unlocks this app until you leave it";
        if (d == DURATION_SCREEN_OFF) return "unlocks this app until the screen turns off";
        return "unlocks this app for " + d + (d == 1 ? " minute" : " minutes");
    }

    // ---- v1.3.0: user-editable trigger exclusions ----

    /**
     * Apps that must NEVER trigger a lock prompt, even if they are also on
     * the protected list (exclusion wins). For apps that transiently come
     * to the foreground as part of another app's flow (share sheets,
     * pickers, in-app browsers) where a lock prompt would be wrong.
     */
    public static Set<String> excludedApps(Context ctx) {
        Set<String> stored = prefs(ctx).getStringSet(KEY_EXCLUDED, null);
        return stored == null ? new HashSet<>() : new HashSet<>(stored);
    }

    public static boolean isExcluded(Context ctx, String pkg) {
        return pkg != null && excludedApps(ctx).contains(pkg);
    }

    public static void setExcluded(Context ctx, String pkg, boolean excluded) {
        Set<String> set = excludedApps(ctx);
        if (excluded) {
            set.add(pkg);
            // An excluded app must not keep a live unlock session either:
            // it is out of the locking game entirely.
            Session.lockPackage(pkg);
        } else {
            set.remove(pkg);
            // Exclusion REMOVAL is a policy strengthening (M02): the app
            // is in the locking game again, so any authentication request
            // still armed for it from before must die here. (It cannot
            // hold a live session — exclusion killed it on the way in —
            // and the policy revision changes too, which independently
            // invalidates sessions and requests.)
            Session.cancelPending(pkg);
        }
        prefs(ctx).edit().putStringSet(KEY_EXCLUDED, set).apply();
        Session.notePolicyMutation(ctx); // v1.3.2 (C01): policy input
    }

    // ---- v1.3.0: feature toggles ----

    /** Instant lock shield: an opaque cover is raised the moment a locked
     *  app comes to the foreground, before the authentication UI. Default ON. */
    public static boolean shieldEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SHIELD, true);
    }

    public static void setShieldEnabled(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_SHIELD, value).apply();
    }

    /** Recents preview cover: raise the shield when a still-locked protected
     *  app is left, so its Recents entry is covered. Default ON. */
    public static boolean recentsCoverEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_RECENTS_COVER, true);
    }

    public static void setRecentsCoverEnabled(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_RECENTS_COVER, value).apply();
    }

    /** Hide notifications of locked apps (needs the notification-access
     *  grant as well; see NotificationGuardService). Default OFF. */
    public static boolean hideNotifications(Context ctx) {
        return prefs(ctx).getBoolean(KEY_HIDE_NOTIFICATIONS, false);
    }

    public static void setHideNotifications(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_HIDE_NOTIFICATIONS, value).apply();
    }

    /** v1.3.6: while notifications are being held for a locked app, also
     *  post a content-free placeholder for it in the shade — the app's
     *  label and the held count, never any of its words — so the owner
     *  can SEE that something is waiting while it stays private (Chris,
     *  Dec 29, 2026: "I can see I have a notification from her but it's
     *  still private because it shows absolutely nothing"). Default ON:
     *  it is his explicit ask. Inert unless hideNotifications is on and
     *  notification access is granted; see NotificationGuardService. */
    public static boolean showNotificationPlaceholder(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SHOW_PLACEHOLDER, true);
    }

    public static void setShowNotificationPlaceholder(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_SHOW_PLACEHOLDER, value).apply();
    }

    /** Accessibility-service detection accelerator (the service must also
     *  be enabled in Android Settings). Default OFF. */
    public static boolean a11yDetectionEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_A11Y_DETECTION, false);
    }

    public static void setA11yDetectionEnabled(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_A11Y_DETECTION, value).apply();
    }

    /**
     * Optional foreground inactivity timeout (Dot's suggestion): after this
     * many minutes of continuous use of an unlocked protected app, it locks
     * again and asks for authentication. 0 = off (default).
     */
    public static int inactivityMinutes(Context ctx) {
        return prefs(ctx).getInt(KEY_INACTIVITY_MINUTES, 0);
    }

    public static void setInactivityMinutes(Context ctx, int minutes) {
        prefs(ctx).edit().putInt(KEY_INACTIVITY_MINUTES, minutes).apply();
        Session.notePolicyMutation(ctx); // v1.3.2 (C01): policy input
    }

    /** Intruder selfie on failed unlock attempts (also needs the Camera
     *  permission). Default OFF (Dot Round 7, M07 / PRIV-01): a camera
     *  feature is a separate, informed opt-in — the owner turns it on
     *  in Settings, which is also where the Camera permission is
     *  requested (just-in-time, never at onboarding). */
    public static boolean selfieEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SELFIE_ENABLED, false);
    }

    public static void setSelfieEnabled(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_SELFIE_ENABLED, value).apply();
    }

    // ---- v1.3.0: lock-newly-installed-apps prompt ----

    /** When a new app is installed, ask whether to protect it. Default ON. */
    public static boolean lockNewAppsEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_LOCK_NEW_APPS, true);
    }

    public static void setLockNewAppsEnabled(Context ctx, boolean value) {
        prefs(ctx).edit().putBoolean(KEY_LOCK_NEW_APPS, value).apply();
    }

    /** Newly installed packages awaiting a protect / ignore decision. */
    public static Set<String> pendingNewApps(Context ctx) {
        Set<String> stored = prefs(ctx).getStringSet(KEY_PENDING_NEW_APPS, null);
        return stored == null ? new HashSet<>() : new HashSet<>(stored);
    }

    public static void addPendingNewApp(Context ctx, String pkg) {
        Set<String> set = pendingNewApps(ctx);
        set.add(pkg);
        prefs(ctx).edit().putStringSet(KEY_PENDING_NEW_APPS, set).apply();
    }

    public static void removePendingNewApp(Context ctx, String pkg) {
        Set<String> set = pendingNewApps(ctx);
        set.remove(pkg);
        prefs(ctx).edit().putStringSet(KEY_PENDING_NEW_APPS, set).apply();
    }

    // ---- v1.3.0: recovery-code password reset arming ----
    // v1.3.2 (Dot Round 9, C03 / REC-01): the authorization is now a
    // SINGLE-USE, IN-MEMORY token — exactly one can exist, it is
    // consumed AT the credential commit (GateActivity), and it dies
    // with the process. The v1.3.0/v1.3.1 design persisted a 10-minute
    // window in SharedPreferences: any number of gate screens could
    // reuse it inside the window, and a process interruption after the
    // password was replaced but before the window was consumed left a
    // live, reusable reset authorization behind. In-memory state has
    // neither problem by construction. The deadline stays monotonic
    // (10 minutes) plus a boot-count match, as in M04. (The old
    // persisted KEY_RECOVERY_RESET_* values, if any remain in an
    // upgraded install's prefs, are simply never read again.)

    private static boolean resetArmedMemory = false;
    private static long resetDeadlineElapsedMemory = 0;
    private static int resetBootMemory = -2;

    /** Arm the one reset authorization (a fresh arm replaces any
     *  previous one — there is only ever one). */
    public static synchronized void armRecoveryReset(Context ctx) {
        resetArmedMemory = true;
        resetDeadlineElapsedMemory = SystemClock.elapsedRealtime() + 10 * 60_000;
        resetBootMemory = bootCount(ctx);
    }

    /** True while the one reset authorization is live and unexpired.
     *  GateActivity re-checks this AT the credential commit, not just
     *  when the reset flow opens (C03). */
    public static synchronized boolean recoveryResetArmed(Context ctx) {
        if (!resetArmedMemory) return false;
        if (resetBootMemory != bootCount(ctx)) return false; // rebooted since arming
        return SystemClock.elapsedRealtime() < resetDeadlineElapsedMemory;
    }

    /** Consume the authorization. GateActivity calls this the moment
     *  the replacement credential has been committed — never before
     *  (a failed write must not burn the owner's one way back in) and
     *  never after (no reusable authorization may outlive the commit). */
    public static synchronized void clearRecoveryReset(Context ctx) {
        resetArmedMemory = false;
        resetDeadlineElapsedMemory = 0;
        resetBootMemory = -2;
    }

    // ---- v1.3.2 (C03): one-transaction settings write for restore ----

    /**
     * Write EVERY settings value that lives in this store in ONE
     * Editor commit and report whether it durably succeeded
     * (DATA-02). BackupManager's restore uses this so the prefs half
     * of a restore is a single logical transaction with a truthful
     * outcome, instead of ~15 independent apply() calls whose failures
     * could neither be detected nor rolled back. Callers pass the
     * complete value set (restore replaces, never merges).
     */
    public static boolean applyRestoredSettings(Context ctx,
            Set<String> protectedSet, Set<String> excludedSet,
            Set<String> methodOverrides, int defaultMethod,
            int unlockDuration, int gateTimeout, boolean lockOnScreenOff,
            boolean shield, boolean recentsCover, boolean hideNotifications,
            boolean a11yDetection, boolean selfie, int inactivityMinutes,
            boolean lockNewApps) {
        return prefs(ctx).edit()
                .putStringSet(KEY_PROTECTED, new HashSet<>(protectedSet))
                .putStringSet(KEY_EXCLUDED, new HashSet<>(excludedSet))
                .putStringSet(KEY_APP_METHODS, new HashSet<>(methodOverrides))
                .putInt(KEY_DEFAULT_METHOD, defaultMethod)
                .putInt(KEY_UNLOCK_DURATION, unlockDuration)
                .putInt(KEY_GATE_TIMEOUT, gateTimeout)
                .putBoolean(KEY_LOCK_ON_SCREEN_OFF, lockOnScreenOff)
                .putBoolean(KEY_SHIELD, shield)
                .putBoolean(KEY_RECENTS_COVER, recentsCover)
                .putBoolean(KEY_HIDE_NOTIFICATIONS, hideNotifications)
                .putBoolean(KEY_A11Y_DETECTION, a11yDetection)
                .putBoolean(KEY_SELFIE_ENABLED, selfie)
                .putInt(KEY_INACTIVITY_MINUTES, inactivityMinutes)
                .putBoolean(KEY_LOCK_NEW_APPS, lockNewApps)
                .commit();
    }
}
