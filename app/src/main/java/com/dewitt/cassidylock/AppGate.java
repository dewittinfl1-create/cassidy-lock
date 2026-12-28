package com.dewitt.cassidylock;

import android.content.Context;
import android.os.SystemClock;

/**
 * Cassidy Lock's OWN gate session (v1.2) — separate from {@link Session},
 * which governs protected apps (unlock-until-screen-off, unchanged).
 *
 * Chris's catch on v1.1: once the app password was entered, Cassidy Lock
 * itself stayed open indefinitely — anyone who picked up the phone could
 * open it and switch protection off. So the admin UI now re-locks after
 * the app has spent a configurable timeout in the BACKGROUND (default
 * 5 minutes; Settings offers Immediate / 1 / 5 / 15).
 *
 * How it works:
 *  - A successful gate authentication is recorded persistently as a
 *    monotonic timestamp (SystemClock.elapsedRealtime) + boot count.
 *    Wall-clock changes can't extend or shorten the window.
 *  - CassidyLockApp's activity-lifecycle tracker calls
 *    {@link #onAppBackgrounded} when the LAST activity stops and
 *    {@link #onAppForegrounded} when the first one starts again. The
 *    away-duration is (foreground elapsed) − (background elapsed); if it
 *    meets the timeout, the recorded authentication is invalidated and
 *    the next admin screen shown demands the gate again.
 *  - Because the record is persistent (not just an in-memory flag), a
 *    process kill doesn't launder the window: on relaunch,
 *    {@link #evaluateStartup} applies the same check. If the process died
 *    while the app was in the foreground (no background record exists),
 *    the fallback measures from the authentication timestamp itself.
 *  - A reboot invalidates unconditionally: the boot count won't match
 *    and the monotonic clock has reset.
 */
public final class AppGate {

    private AppGate() {}

    /** Record a successful gate authentication (called on gate success). */
    public static void recordAuthenticated(Context ctx) {
        Prefs.recordGateAuth(ctx);
    }

    /** Forget the gate authentication: the password is required again. */
    public static void invalidate(Context ctx) {
        Prefs.clearGateAuth(ctx);
    }

    /**
     * True while a recorded gate authentication is still valid. Validity is
     * decided at background/foreground/startup transitions (which call the
     * evaluate methods below); within one continuous foreground session
     * this simply reports the recorded state.
     */
    public static boolean isAuthenticated(Context ctx) {
        if (Prefs.gateAuthElapsed(ctx) <= 0) return false;
        // A reboot since authentication resets the monotonic clock; the
        // boot-count check catches it even if no transition was evaluated.
        return Prefs.gateAuthBoot(ctx) == Prefs.bootCount(ctx);
    }

    /** The whole app just went to the background (last activity stopped). */
    public static void onAppBackgrounded(Context ctx) {
        if (Prefs.gateAuthElapsed(ctx) > 0) {
            Prefs.recordGateBackground(ctx);
        }
    }

    /** The app just returned to the foreground (first activity started). */
    public static void onAppForegrounded(Context ctx) {
        evaluateAway(ctx, false);
    }

    /**
     * Process (re)launch — e.g. the app was killed while backgrounded, or
     * even while in the foreground, and is now starting again. Applies the
     * same away-check; with no background record on file (killed from the
     * foreground), falls back to measuring from the authentication time.
     */
    public static void evaluateStartup(Context ctx) {
        evaluateAway(ctx, true);
    }

    private static void evaluateAway(Context ctx, boolean startupFallback) {
        if (Prefs.gateAuthElapsed(ctx) <= 0) {
            Prefs.clearGateBackground(ctx);
            return;
        }
        if (Prefs.gateAuthBoot(ctx) != Prefs.bootCount(ctx)) {
            invalidate(ctx); // rebooted since authentication
            return;
        }
        long timeoutMs = Prefs.gateTimeoutMinutes(ctx) * 60_000L;
        long bgElapsed = Prefs.gateBackgroundElapsed(ctx);
        if (bgElapsed > 0) {
            if (Prefs.gateBackgroundBoot(ctx) != Prefs.bootCount(ctx)) {
                invalidate(ctx); // backgrounded before a reboot
                return;
            }
            long awayMs = SystemClock.elapsedRealtime() - bgElapsed;
            Prefs.clearGateBackground(ctx);
            if (awayMs >= timeoutMs) {
                invalidate(ctx);
            }
        } else if (startupFallback) {
            // Killed while in the foreground: no background record exists,
            // so measure from the authentication itself. This can only
            // shorten the window (auth precedes any use), never extend it.
            long sinceAuthMs = SystemClock.elapsedRealtime() - Prefs.gateAuthElapsed(ctx);
            if (sinceAuthMs >= timeoutMs) {
                invalidate(ctx);
            }
        }
    }
}
