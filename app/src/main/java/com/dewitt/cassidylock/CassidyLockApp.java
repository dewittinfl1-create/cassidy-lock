package com.dewitt.cassidylock;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/**
 * Application entry point. Jobs, in order:
 *  1. Preserve the previous process's last startup breadcrumb before this
 *     process overwrites it (StartupTrace rotation, v1.2).
 *  2. Install the crash catcher as early as possible in every process, so
 *     any uncaught exception anywhere leaves a readable report behind.
 *  3. Track whole-app foreground/background transitions for the app-self
 *     gate re-lock timer (AppGate, v1.2), and evaluate the away-window at
 *     process start (covers the process being killed and relaunched).
 * Kept deliberately defensive — this class itself must never be a crash
 * source.
 *
 * v1.2.1 (Dot Round 4, mandatory pre-install check 1): the lifecycle
 * accounting below counts ONLY Cassidy Lock's own ADMIN activities
 * (Main / Gate / Settings / AppList). LockActivity — the protected-app
 * lock screen — runs in this same process, and v1.2 let it participate:
 * its start triggered a foreground evaluation that consumed the
 * recorded background timestamp, and its stop wrote a fresh one, so
 * every protected-app unlock restarted the admin away-clock and the
 * admin window could be extended indefinitely by ordinary use. Neither
 * authentication policy may feed the other: LockActivity (and the
 * CrashActivity recovery screen) are invisible to AppGate accounting.
 */
public class CassidyLockApp extends Application {

    private int startedAdminActivities = 0;

    /** Activities that make up Cassidy Lock's own administrative UI.
     *  Only these participate in AppGate's foreground/away accounting. */
    private static boolean isAdminActivity(Activity a) {
        return a instanceof MainActivity
                || a instanceof GateActivity
                || a instanceof SettingsActivity
                || a instanceof AppListActivity
                // v1.3.0 parity screens are admin surfaces too: leaving
                // them past the gate timeout re-gates like any other.
                || a instanceof SecurityActivity
                || a instanceof SelfiesActivity
                || a instanceof HistoryActivity
                || a instanceof ProfilesActivity
                || a instanceof ProfileEditActivity
                || a instanceof NewAppsActivity;
        // RecoveryActivity and ShieldActivity are deliberately NOT admin
        // activities: the recovery screen exists for a locked-out owner
        // (it must not bounce to the gate it is unlocking), and the
        // shield is the watcher's cover, not an admin surface.
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // Rotation FIRST, before this process writes any marker of its own.
        StartupTrace.beginProcess(this);
        StartupTrace.mark(this, "APP_00 application created");
        try {
            CrashReporter.install(this);
        } catch (Throwable ignored) {
            // The reporter is best-effort diagnostics; never block startup.
        }
        StartupTrace.mark(this, "APP_01 crash handler installed");
        try {
            // If the previous process died while the app was away past the
            // gate timeout, the recorded gate authentication must not
            // survive into this process.
            AppGate.evaluateStartup(this);
        } catch (Throwable ignored) {
            // Gate bookkeeping is best-effort here; the admin screens
            // re-check AppGate.isAuthenticated themselves.
        }
        try {
            registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
                @Override
                public void onActivityStarted(Activity activity) {
                    if (!isAdminActivity(activity)) return;
                    if (startedAdminActivities == 0) {
                        try {
                            AppGate.onAppForegrounded(CassidyLockApp.this);
                        } catch (Throwable ignored) {
                        }
                    }
                    startedAdminActivities++;
                }

                @Override
                public void onActivityStopped(Activity activity) {
                    if (!isAdminActivity(activity)) return;
                    startedAdminActivities--;
                    if (startedAdminActivities == 0) {
                        try {
                            AppGate.onAppBackgrounded(CassidyLockApp.this);
                        } catch (Throwable ignored) {
                        }
                    }
                }

                @Override public void onActivityCreated(Activity a, Bundle b) {}
                @Override public void onActivityResumed(Activity a) {}
                @Override public void onActivityPaused(Activity a) {}
                @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                @Override public void onActivityDestroyed(Activity a) {}
            });
        } catch (Throwable ignored) {
            // If lifecycle tracking ever failed to register, the gate falls
            // back to process-start evaluation only — fail-safe direction
            // is still toward re-locking, never toward staying open.
        }
    }
}
