package com.dewitt.cassidylock;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

/**
 * The instant lock shield (v1.3.0): an opaque, content-free cover that
 * the watcher raises the MOMENT a locked protected app comes to the
 * foreground — before the authentication UI (LockActivity) is up.
 * v1–v1.2.2 launched the lock screen directly; its BiometricPrompt
 * setup could let the protected app's own first frame flash for a
 * fraction of a second. The shield is a dumb, fast activity (no prompt,
 * no password field, nothing to interact with), so the first thing ever
 * shown over a locked app is this cover; LockActivity is launched
 * immediately behind it and takes over.
 *
 * The shield also does the Recents-preview cover job: when a
 * still-locked protected app is left for the launcher/Recents, the
 * watcher raises the shield for it, so the live Recents preview shows
 * this cover rather than the app.
 *
 * Lifecycle: while alive it re-checks every 300 ms and finishes as soon
 * as its target is unlocked or stops being effectively protected — so a
 * stale shield can never sit over an app the user has legitimately
 * opened. Back goes Home, exactly like the lock screen.
 *
 * v1.3.1 (Dot Round 7, M05) — cleanup completeness: the self-check now
 * also finishes the shield when protection is toggled OFF or PAUSED (a
 * shield must never outlive the protection state that raised it), and a
 * launch-failure failsafe finishes a shield that has been CONTINUOUSLY
 * in the foreground for 15 s — in the healthy flow LockActivity comes
 * up in front within a second and pauses this shield, resetting the
 * clock, so 15 continuous seconds in front means the authentication UI
 * never arrived (its launch failed); the shield then clears itself and
 * the watcher re-raises shield + lock on its next tick. Bounded and
 * self-healing: the failsafe can never strand the user behind a dead
 * cover, and it never fires during a normal prompt.
 *
 * v1.3.3 (Dot Round 10, C04) — the failsafe now also FEEDS the
 * watcher's launch-failure counter (LockWatchService.noteAuthMissing),
 * so a launch that Android silently blocked — startActivity() returned
 * normally but the auth Activity never appeared — is counted exactly
 * like a thrown launch failure and degrades into the watcher's backoff
 * + protection-health warning instead of looping shield-after-shield
 * forever. The self-check evaluates its legitimate ends first; only a
 * finish caused by the failsafe itself reports.
 *
 * v1.3.5 — episode-dismissal retirement: the self-check ALSO finishes
 * the shield when the watcher records that this shield's gate episode
 * was dismissed without an unlock (a bail-out) at or after the moment
 * this shield was raised (LockWatchService.wasGateDismissedSince).
 * v1.3.4 settled only FUTURE cover raises; a shield already alive
 * from the episode — the dispatch shield sitting behind the gate, or
 * a cover shield the user returns to — had no way to learn its
 * episode was over, and on Chris's phone it stayed the visible face
 * of a dead episode over Home/Recents until a restart. A dismissal
 * finish is a legitimate end: it never reports a launch failure.
 * (The shield's own rendering is unchanged and was never the
 * defect: its layout always draws the target's icon, name and the
 * word "Locked" — the pure-black frames in Chris's screen recording
 * are the FLAG_SECURE blackout Android substitutes for secure
 * windows in recordings, which is correct security behavior and is
 * deliberately kept.)
 */
public class ShieldActivity extends AppCompatActivity {

    public static final String EXTRA_PACKAGE = "target_package";

    /** Continuous-foreground time after which the shield assumes the
     *  authentication UI failed to launch and clears itself (M05). */
    private static final long LAUNCH_FAILSAFE_MS = 15_000;

    private String targetPkg;
    /** Session generation this shield was raised in (v1.3.2, C04). */
    private int raisedGeneration = -1;
    /** Monotonic time this shield was (last) raised — re-stamped on
     *  every (re)launch in applyTarget (v1.3.5). Compared against
     *  the watcher's gate-dismissal stamp: a dismissal recorded at
     *  or after this moment belongs to THIS shield's episode. */
    private long raisedAtElapsed = 0;
    /** Monotonic time this shield last came to the foreground. */
    private long resumedSinceElapsed = 0;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable selfCheck = new Runnable() {
        @Override
        public void run() {
            // Legitimate ends first — the shield's job is done or its
            // world is gone; none of these is a launch failure.
            if (targetPkg == null
                    // v1.3.5: this shield's gate episode was dismissed
                    // without an unlock (a bail-out) after this shield
                    // was raised — the episode is over, and a shield
                    // must never be the surviving face of a dead
                    // episode over the launcher or Recents. A
                    // legitimate end: no launch failure is reported.
                    || LockWatchService.wasGateDismissedSince(
                            targetPkg, raisedAtElapsed)
                    || !Prefs.protectionEnabled(ShieldActivity.this)
                    || Prefs.isPaused(ShieldActivity.this)
                    // v1.3.2 (C04): the request this shield covers has
                    // been SUPERSEDED — a lock-all, screen-off, policy
                    // mutation, or pause bumped the session generation
                    // after the shield was raised. The shield (and with
                    // it the 15 s failsafe clock) is cancelled at once;
                    // the watcher re-gates under the new generation if
                    // the target is still in front and still locked.
                    || Session.generation() != raisedGeneration
                    || Session.isUnlocked(ShieldActivity.this, targetPkg)
                    || !Profiles.isEffectivelyProtected(ShieldActivity.this, targetPkg)) {
                finish();
                return;
            }
            if (SystemClock.elapsedRealtime() - resumedSinceElapsed
                    >= LAUNCH_FAILSAFE_MS) {
                // v1.3.3 (Dot Round 10, C04): the ONLY remaining reason
                // to finish is the failsafe — this shield has sat in
                // front for the full window and the authentication
                // Activity never took over (in the healthy flow it
                // covers the shield within a second, pausing this
                // clock). Report the missing appearance to the
                // watcher's launch-failure counter before clearing:
                // the watcher dedupes against its own deadline check
                // via the pending-appearance slot, and ignores the
                // report when no launch is outstanding (e.g. the
                // Recents cover, which launches no auth Activity).
                LockWatchService.noteAuthMissing(targetPkg, raisedGeneration);
                finish();
                return;
            }
            handler.postDelayed(this, 300);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_shield);
        SystemBarInsets.applyToContentRoot(this);
        applyTarget(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyTarget(intent);
    }

    private void applyTarget(Intent intent) {
        targetPkg = intent.getStringExtra(EXTRA_PACKAGE);
        raisedGeneration = Session.generation();
        raisedAtElapsed = SystemClock.elapsedRealtime(); // v1.3.5
        if (targetPkg == null) {
            finish();
            return;
        }
        String label = targetPkg;
        Drawable icon = null;
        try {
            PackageManager pm = getPackageManager();
            label = pm.getApplicationLabel(pm.getApplicationInfo(targetPkg, 0)).toString();
            icon = pm.getApplicationIcon(targetPkg);
        } catch (Exception ignored) {
        }
        ((TextView) findViewById(R.id.shieldAppName)).setText(label);
        ImageView iconView = findViewById(R.id.shieldAppIcon);
        if (icon != null) {
            iconView.setImageDrawable(icon);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumedSinceElapsed = SystemClock.elapsedRealtime();
        handler.removeCallbacks(selfCheck);
        handler.post(selfCheck);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(selfCheck);
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        home.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(home);
        finish();
    }
}
