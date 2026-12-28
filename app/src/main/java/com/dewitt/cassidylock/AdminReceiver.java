package com.dewitt.cassidylock;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Uninstall deterrent (v1.3.0; renamed from "uninstall protection" in
 * v1.3.1 per Dot Round 7 / CLAIM-01 — the feature deters, it does not
 * protect against a determined removal, and the name now says so):
 * while Cassidy Lock is an active device admin, Android will not
 * uninstall it from the launcher or App info — the user must
 * deactivate the admin first, and that switch lives inside Cassidy
 * Lock's own password-gated settings (Security → Uninstall deterrent),
 * so a casual picker-up of the phone can't simply remove the locker.
 *
 * Honest limit, stated in the UI as well: this is a DETERRENT, not a
 * vault. Anyone who knows Android can still remove the app via Safe
 * Mode or adb, and the owner can always deactivate the admin from
 * inside the app. No policies are requested beyond admin presence
 * itself (the device-admin XML declares no uses-policies powers).
 */
public class AdminReceiver extends DeviceAdminReceiver {

    @Override
    public CharSequence onDisableRequested(Context context, Intent intent) {
        // Android shows this text on the system deactivation screen.
        return "Turning off Cassidy Lock's device admin removes its uninstall "
                + "deterrent. You can turn it back on any time in Cassidy Lock "
                + "→ Settings → Security → Uninstall deterrent.";
    }
}
