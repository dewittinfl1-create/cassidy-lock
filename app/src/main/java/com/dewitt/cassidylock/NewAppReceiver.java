package com.dewitt.cassidylock;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;

import androidx.core.app.NotificationCompat;

/**
 * Lock-newly-installed-apps prompt (v1.3.0): when a NEW app is
 * installed (not an update — EXTRA_REPLACING is skipped), record it as
 * pending and post a notification asking the owner to decide: protect
 * it or ignore it. The decision screen is NewAppsActivity; the main
 * screen also shows the pending count, so the prompt survives a missed
 * notification. System apps are never prompted for.
 */
public class NewAppReceiver extends BroadcastReceiver {

    private static final String CHANNEL_ID = "new_apps";
    private static final int NOTIFICATION_ID = 2001;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_PACKAGE_ADDED.equals(intent.getAction())) return;
        if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;
        if (!Prefs.lockNewAppsEnabled(context)) return;
        if (intent.getData() == null) return;
        String pkg = intent.getData().getSchemeSpecificPart();
        if (pkg == null || pkg.equals(context.getPackageName())) return;
        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo(pkg, 0);
            if ((info.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return;
        } catch (Exception e) {
            return;
        }
        if (Prefs.isProtected(context, pkg)) return;
        if (Prefs.pendingNewApps(context).contains(pkg)) return;
        Prefs.addPendingNewApp(context, pkg);
        postPrompt(context, pkg);
    }

    private void postPrompt(Context context, String pkg) {
        try {
            NotificationManager nm = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "New app installed", NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(channel);

            String label = pkg;
            try {
                label = context.getPackageManager().getApplicationLabel(
                        context.getPackageManager().getApplicationInfo(pkg, 0)).toString();
            } catch (Exception ignored) {
            }
            Intent open = new Intent(context, NewAppsActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pending = PendingIntent.getActivity(context, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            NotificationCompat.Builder b = new NotificationCompat.Builder(context, CHANNEL_ID)
                    .setContentTitle("New app installed: " + label)
                    .setContentText("Tap to choose whether Cassidy Lock should protect it.")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setContentIntent(pending)
                    .setAutoCancel(true);
            nm.notify(NOTIFICATION_ID, b.build());
        } catch (Exception ignored) {
            // No notification permission (Android 13+): the pending entry
            // is already saved and the main screen shows it — the prompt
            // is not lost, just quieter.
        }
    }
}
