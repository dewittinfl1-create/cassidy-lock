package com.dewitt.cassidylock;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;

/**
 * Startup breadcrumbs (v1.1, after the v1 launch crash): each risky
 * initialization stage records a marker as it is REACHED, so if the process
 * dies, the crash report can name the last stage that started — the stage
 * after it is where the failure lives. Markers carry no user data: just a
 * stage code, a timestamp, the process id and the build id.
 *
 * v1.2 (Dot Round 2 qualification iii): markers belong to a PROCESS, and a
 * new process must not silently overwrite the crashed process's trail
 * before diagnostics read it. So at process start, {@link #beginProcess}
 * ROTATES the previous process's last record into a preserved "previous"
 * slot before the new process writes its own markers. The crash handler
 * (running inside the dying process) reads {@link #lastStage}; the
 * ApplicationExitInfo synthesizer (running in the NEXT process, reporting
 * on the previous one's death) reads {@link #previousStage}.
 */
public final class StartupTrace {

    private static final String STORE = "startup_trace";
    private static final String KEY_STAGE = "last_stage";
    private static final String KEY_AT = "last_stage_at";
    private static final String KEY_PID = "last_stage_pid";
    private static final String KEY_BUILD = "last_stage_build";
    private static final String PKEY_STAGE = "prev_stage";
    private static final String PKEY_AT = "prev_stage_at";
    private static final String PKEY_PID = "prev_stage_pid";
    private static final String PKEY_BUILD = "prev_stage_build";

    private StartupTrace() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    private static String buildId() {
        return BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")";
    }

    /**
     * Call FIRST in Application.onCreate, before any mark(): preserves the
     * previous process's last breadcrumb (stage, time, pid, build) in the
     * "previous" slot, where this process's own markers can't clobber it.
     */
    public static void beginProcess(Context ctx) {
        try {
            SharedPreferences p = prefs(ctx);
            String stage = p.getString(KEY_STAGE, null);
            if (stage == null) return;
            p.edit()
                    .putString(PKEY_STAGE, stage)
                    .putLong(PKEY_AT, p.getLong(KEY_AT, 0))
                    .putInt(PKEY_PID, p.getInt(KEY_PID, 0))
                    .putString(PKEY_BUILD, p.getString(KEY_BUILD, ""))
                    .commit();
        } catch (Exception ignored) {
            // Breadcrumbs are best-effort; never a crash source themselves.
        }
    }

    public static void mark(Context ctx, String stage) {
        try {
            // commit(), not apply(): the marker must survive a crash that
            // could arrive microseconds later.
            prefs(ctx).edit()
                    .putString(KEY_STAGE, stage)
                    .putLong(KEY_AT, System.currentTimeMillis())
                    .putInt(KEY_PID, Process.myPid())
                    .putString(KEY_BUILD, buildId())
                    .commit();
        } catch (Exception ignored) {
            // Breadcrumbs are best-effort; never a crash source themselves.
        }
    }

    /** The CURRENT process's last recorded stage (used by the crash handler). */
    public static String lastStage(Context ctx) {
        try {
            SharedPreferences p = prefs(ctx);
            return format(p.getString(KEY_STAGE, null), p.getLong(KEY_AT, 0),
                    p.getInt(KEY_PID, 0), p.getString(KEY_BUILD, ""));
        } catch (Exception e) {
            return "(unreadable)";
        }
    }

    /** The PREVIOUS process's last recorded stage, preserved by
     *  {@link #beginProcess} (used by the exit-info synthesizer). */
    public static String previousStage(Context ctx) {
        try {
            SharedPreferences p = prefs(ctx);
            return format(p.getString(PKEY_STAGE, null), p.getLong(PKEY_AT, 0),
                    p.getInt(PKEY_PID, 0), p.getString(PKEY_BUILD, ""));
        } catch (Exception e) {
            return "(unreadable)";
        }
    }

    private static String format(String stage, long at, int pid, String build) {
        if (stage == null) return "(none recorded)";
        StringBuilder sb = new StringBuilder(stage);
        sb.append(" @ ").append(at);
        if (pid > 0) sb.append(" (pid ").append(pid);
        if (build != null && !build.isEmpty()) {
            sb.append(pid > 0 ? ", build " : " (build ").append(build);
        }
        if (pid > 0 || (build != null && !build.isEmpty())) sb.append(")");
        return sb.toString();
    }
}
