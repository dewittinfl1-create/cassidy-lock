package com.dewitt.cassidylock;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Intruder selfies (v1.3.0): JPEG captures taken by the front camera
 * after a failed unlock attempt, stored in app-private internal storage
 * (files/selfies/selfie_<epochMillis>.jpg) — never in the gallery,
 * never uploaded anywhere (the app has no network permission). Capped
 * at 50 photos; the oldest are deleted as new ones arrive.
 */
public final class SelfieStore {

    private static final int MAX_SELFIES = 50;

    private SelfieStore() {}

    public static File dir(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getFilesDir(), "selfies");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File newFile(Context ctx) {
        return new File(dir(ctx), "selfie_" + System.currentTimeMillis() + ".jpg");
    }

    /** All selfie files, newest first. */
    public static List<File> list(Context ctx) {
        File[] files = dir(ctx).listFiles((d, name) -> name.endsWith(".jpg"));
        List<File> out = new ArrayList<>();
        if (files != null) {
            Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            out.addAll(Arrays.asList(files));
        }
        return out;
    }

    /** Enforce the cap after a new capture (called by IntruderCam). */
    public static void prune(Context ctx) {
        List<File> files = list(ctx);
        for (int i = MAX_SELFIES; i < files.size(); i++) {
            try {
                files.get(i).delete();
            } catch (Exception ignored) {
            }
        }
    }

    public static void deleteAll(Context ctx) {
        for (File f : list(ctx)) {
            try {
                f.delete();
            } catch (Exception ignored) {
            }
        }
    }
}
