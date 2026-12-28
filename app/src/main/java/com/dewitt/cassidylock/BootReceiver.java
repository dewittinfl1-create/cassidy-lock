package com.dewitt.cassidylock;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import androidx.core.content.ContextCompat;

/**
 * Restarts the watcher after a reboot, and after the app itself is
 * updated in place (ACTION_MY_PACKAGE_REPLACED) — but only if the user
 * had protection switched on. (Some builds restrict foreground-service
 * starts from the background; if that happens, protection simply resumes
 * the next time the user opens Cassidy Lock — nothing is ever locked out.)
 *
 * v1.2.2: the package-replaced case matters because an in-place update
 * kills the watcher process and nothing restarted it, so the main screen
 * showed "Protection ON, but the watcher is not confirmed running" until
 * the user toggled protection off and on by hand. Both broadcasts are on
 * Android's exemption list for background foreground-service starts, and
 * the service still self-validates on start (it stops itself if
 * protection is off), so this receiver and the service check the same
 * condition independently.
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        if (!Prefs.protectionEnabled(context)) return;
        Session.lock();
        try {
            ContextCompat.startForegroundService(
                    context, new Intent(context, LockWatchService.class));
        } catch (Exception ignored) {
            // Blocked from starting in the background on this build; see note above.
        }
    }
}
