package com.dewitt.cassidylock;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Accessibility-service detection option (v1.3.0): an OPTIONAL second
 * detector alongside the usage-stats watcher. Usage-stats polling has
 * up to ~250 ms of latency; window-state events arrive the moment a
 * window changes, so with this service enabled (in Android Settings →
 * Accessibility, after turning the option on in Cassidy Lock), a
 * protected app's appearance pokes the watcher to re-check immediately
 * and the shield/lock lands noticeably sooner.
 *
 * Privacy posture, by construction: the service's configuration
 * declares canRetrieveWindowContent=false — it CANNOT read screen
 * content, text, or view trees. It receives only "which package's
 * window came forward" events, the same fact the usage-stats watcher
 * already polls for, and it is inert unless the in-app option is on.
 */
public class DetectAccessibilityService extends AccessibilityService {

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();
        if (pkg.equals(getPackageName())) return;
        if (!Prefs.a11yDetectionEnabled(this)) return;
        if (!Prefs.protectionEnabled(this) || Prefs.isPaused(this)) return;
        if (Session.isUnlocked(this, pkg)) return;
        if (!Profiles.isEffectivelyProtected(this, pkg)) return;
        try {
            Intent poke = new Intent(this, LockWatchService.class);
            poke.setAction(LockWatchService.ACTION_RECHECK);
            startService(poke);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt: the service produces no feedback.
    }
}
