package com.dewitt.cassidylock;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Unlock history (v1.3.0): a small, on-device-only log of authentication
 * events — successful unlocks (and which method), failed attempts,
 * intruder selfies, "Lock all now", and recovery-code use. Newest first,
 * capped at 100 entries. Stored in a private SharedPreferences store as
 * newline-joined "timestamp|type|package|detail" rows. Nothing here
 * ever leaves the phone (there is no network permission to leave with).
 */
public final class HistoryLog {

    private static final String STORE = "history";
    private static final String KEY_LOG = "log";
    private static final int MAX_ENTRIES = 100;

    public static final String UNLOCK = "Unlocked";
    public static final String UNLOCK_FAILED = "Failed unlock attempt";
    public static final String SELFIE = "Intruder selfie taken";
    public static final String GATE = "Settings opened";
    public static final String GATE_FAILED = "Failed settings-password attempt";
    public static final String LOCK_ALL = "Lock all now";
    public static final String RECOVERY = "Recovery code used";
    /** v1.3.2 (C04): the watcher could not present the lock screen
     *  after bounded retries — an honest protection-health warning. */
    public static final String PROTECTION_WARNING = "Protection warning";

    private HistoryLog() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    public static void record(Context ctx, String type, String pkg, String detail) {
        try {
            String row = System.currentTimeMillis() + "|" + clean(type) + "|"
                    + clean(pkg == null ? "" : pkg) + "|" + clean(detail == null ? "" : detail);
            String existing = prefs(ctx).getString(KEY_LOG, "");
            String joined = existing.isEmpty() ? row : row + "\n" + existing;
            String[] rows = joined.split("\n");
            if (rows.length > MAX_ENTRIES) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < MAX_ENTRIES; i++) {
                    if (i > 0) sb.append('\n');
                    sb.append(rows[i]);
                }
                joined = sb.toString();
            }
            prefs(ctx).edit().putString(KEY_LOG, joined).apply();
        } catch (Exception ignored) {
            // History is best-effort; it must never disturb an auth flow.
        }
    }

    private static String clean(String s) {
        return s.replace('|', '/').replace('\n', ' ');
    }

    /** Display rows, newest first: "Dec 27, 9:41 PM — Unlocked — Muse (Fingerprint/face)". */
    public static List<String> entries(Context ctx) {
        List<String> out = new ArrayList<>();
        String log = prefs(ctx).getString(KEY_LOG, "");
        if (log.isEmpty()) return out;
        SimpleDateFormat fmt = new SimpleDateFormat("MMM d, h:mm a", Locale.getDefault());
        for (String row : log.split("\n")) {
            String[] parts = row.split("\\|", -1);
            if (parts.length < 4) continue;
            long ts;
            try {
                ts = Long.parseLong(parts[0]);
            } catch (NumberFormatException e) {
                continue;
            }
            StringBuilder sb = new StringBuilder();
            sb.append(fmt.format(new Date(ts))).append(" — ").append(parts[1]);
            if (!parts[2].isEmpty()) {
                sb.append(" — ").append(labelFor(ctx, parts[2]));
            }
            if (!parts[3].isEmpty()) {
                sb.append(" (").append(parts[3]).append(")");
            }
            out.add(sb.toString());
        }
        return out;
    }

    private static String labelFor(Context ctx, String pkg) {
        try {
            return ctx.getPackageManager()
                    .getApplicationLabel(ctx.getPackageManager().getApplicationInfo(pkg, 0))
                    .toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    public static void clear(Context ctx) {
        prefs(ctx).edit().remove(KEY_LOG).apply();
    }
}
