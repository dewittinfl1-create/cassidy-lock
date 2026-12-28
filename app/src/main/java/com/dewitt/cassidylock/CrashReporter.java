package com.dewitt.cassidylock;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Built-in crash catcher (added in v1.1 after the v1 launch crash reached a
 * real device with no diagnostics available).
 *
 * Installs a default uncaught-exception handler that synchronously writes
 * the full stack trace to app-private storage, then delegates to the
 * previously installed handler so the process still terminates normally
 * (no silent swallow, no crash loop). On the next launch, MainActivity
 * checks for a saved trace and shows CrashActivity instead of the main UI.
 */
public final class CrashReporter {

    private static final String DIR_NAME = "crash";
    private static final String FILE_NAME = "last_crash.txt";
    private static boolean installed = false;

    private CrashReporter() {}

    public static synchronized void install(Context appContext) {
        if (installed) return;
        installed = true;
        final Context ctx = appContext.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                StringWriter sw = new StringWriter();
                PrintWriter pw = new PrintWriter(sw);
                pw.println("Cassidy Lock crash report");
                pw.println("Time: " + new SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date()));
                pw.println("Version: " + BuildConfig.VERSION_NAME
                        + " (" + BuildConfig.VERSION_CODE + "), edition "
                        + BuildConfig.EDITION_NAME);
                pw.println("Device: " + Build.MANUFACTURER + " " + Build.MODEL);
                pw.println("Android: " + Build.VERSION.RELEASE
                        + " (SDK " + Build.VERSION.SDK_INT + "), app target SDK 35");
                pw.println("Last startup stage reached: " + StartupTrace.lastStage(ctx));
                pw.println("Thread: " + thread.getName());
                pw.println();
                throwable.printStackTrace(pw);
                pw.flush();

                // Bounded write: a pathological trace must not fill storage.
                String text = sw.toString();
                if (text.length() > 32_768) {
                    text = text.substring(0, 32_768) + "\n[report truncated at 32 KB]\n";
                }
                File dir = new File(ctx.getFilesDir(), DIR_NAME);
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File file = new File(dir, FILE_NAME);
                try (FileOutputStream out = new FileOutputStream(file, false)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                    out.getFD().sync();
                }
            } catch (Throwable ignored) {
                // Never let the reporter itself become the crash.
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                } else {
                    // No system handler to delegate to: make sure we die.
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(10);
                }
            }
        });
    }

    private static File crashFile(Context ctx) {
        return new File(new File(ctx.getApplicationContext().getFilesDir(), DIR_NAME),
                FILE_NAME);
    }

    public static boolean hasCrash(Context ctx) {
        try {
            File f = crashFile(ctx);
            return f.isFile() && f.length() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static String readCrash(Context ctx) {
        try {
            File f = crashFile(ctx);
            if (!f.isFile()) return "(no crash report found)";
            byte[] bytes = Files.readAllBytes(f.toPath());
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "(could not read the crash report: " + e + ")";
        }
    }

    /**
     * Complementary diagnostic (Dot's Round 1 suggestion): the uncaught-
     * exception handler can miss deaths that happen before it installs,
     * in providers/startup initializers, or natively. Android's
     * ApplicationExitInfo (API 30+) remembers why the previous process
     * died. If the last death was a crash and no handler report exists,
     * synthesize a minimal report so the recovery screen still shows
     * something truthful instead of nothing. Each exit is reported once:
     * its timestamp is remembered when the report is cleared.
     */
    public static void captureExitInfo(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
            if (hasCrash(ctx)) return;
            ActivityManager am = (ActivityManager)
                    ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(
                    ctx.getPackageName(), 0, 1);
            if (exits == null || exits.isEmpty()) return;
            ApplicationExitInfo info = exits.get(0);
            int reason = info.getReason();
            if (reason != ApplicationExitInfo.REASON_CRASH
                    && reason != ApplicationExitInfo.REASON_CRASH_NATIVE) {
                return;
            }
            SharedPreferences p = ctx.getApplicationContext()
                    .getSharedPreferences("crash_reporter", Context.MODE_PRIVATE);
            if (info.getTimestamp() <= p.getLong("exitinfo_seen_ts", 0)) return;

            String text = "Cassidy Lock crash report (from system exit info — "
                    + "the in-app handler did not capture a stack trace for this one)\n"
                    + "Time of exit: " + new SimpleDateFormat(
                            "yyyy-MM-dd HH:mm:ss Z", Locale.US)
                            .format(new Date(info.getTimestamp())) + "\n"
                    + "Version: " + BuildConfig.VERSION_NAME
                    + " (" + BuildConfig.VERSION_CODE + "), edition "
                    + BuildConfig.EDITION_NAME + "\n"
                    + "Device: " + Build.MANUFACTURER + " " + Build.MODEL + "\n"
                    + "Android: " + Build.VERSION.RELEASE
                    + " (SDK " + Build.VERSION.SDK_INT + ")\n"
                    + "Reason: " + (reason == ApplicationExitInfo.REASON_CRASH
                            ? "CRASH" : "CRASH_NATIVE")
                    + " — " + info.getDescription() + "\n"
                    // This report describes the PREVIOUS process's death,
                    // so it must quote THAT process's breadcrumb — the
                    // current process's own markers would name the wrong
                    // stage (Dot Round 2 qualification iii).
                    + "Last startup stage reached (previous process): "
                    + StartupTrace.previousStage(ctx) + "\n";
            File dir = new File(ctx.getFilesDir(), DIR_NAME);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(
                    new File(dir, FILE_NAME), false)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            p.edit().putLong("exitinfo_pending_ts", info.getTimestamp()).apply();
        } catch (Exception ignored) {
            // Diagnostics only; never a startup blocker.
        }
    }

    public static void clearCrash(Context ctx) {
        try {
            File f = crashFile(ctx);
            if (f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            // Remember any exit-info-sourced exit as seen, so the same old
            // death isn't re-reported on every launch.
            SharedPreferences p = ctx.getApplicationContext()
                    .getSharedPreferences("crash_reporter", Context.MODE_PRIVATE);
            long pending = p.getLong("exitinfo_pending_ts", 0);
            if (pending > 0) {
                p.edit().putLong("exitinfo_seen_ts", pending)
                        .remove("exitinfo_pending_ts").apply();
            }
        } catch (Exception ignored) {
        }
    }
}
