package com.dewitt.cassidylock;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.os.PowerManager;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.HashSet;
import java.util.Set;

/**
 * Foreground service that watches which app is in the foreground
 * (UsageStatsManager, polled every 250 ms with an incremental event cursor).
 * When a protected app comes forward while the session is locked, it launches
 * LockActivity — a real Activity that hosts the biometric prompt. (The
 * "draw over other apps" permission is still requested in onboarding, but
 * only because holding it is the documented exemption that lets a background
 * service launch that Activity; authentication itself never lives in an
 * overlay.)
 *
 * Session rule: a successful unlock lasts until the screen turns off
 * (a dynamically registered ACTION_SCREEN_OFF receiver re-locks) — never
 * merely because the user left and came back.
 *
 * Fail-open rule: if foreground identification is uncertain (usage access
 * missing, query fails, no events), the watcher does nothing rather than
 * risk trapping the user behind a lock screen that doesn't belong.
 */
public class LockWatchService extends Service {

    private static final String CHANNEL_ID = "watcher";
    private static final int NOTIFICATION_ID = 1001;
    public static final String ACTION_PAUSE = "com.dewitt.cassidylock.PAUSE";
    /** v1.3.0: "Lock all now" (notification action / QS tile / main
     *  screen button) — lock every app immediately and re-gate the
     *  current foreground app on the next tick. */
    public static final String ACTION_LOCK_NOW = "com.dewitt.cassidylock.LOCK_NOW";
    /** v1.3.0: the accessibility detector pokes this when a protected
     *  app's window comes forward, so the watcher re-checks NOW instead
     *  of at the next 250 ms poll. */
    public static final String ACTION_RECHECK = "com.dewitt.cassidylock.RECHECK";
    private static final long PAUSE_MINUTES = 30;

    private static final long POLL_MS = 250;
    /** Re-read a small overlap window each poll; events are deduped by timestamp+package. */
    private static final long OVERLAP_MS = 2_000;
    /** Minimum gap between two lock-screen launches for the same target+generation. */
    private static final long LAUNCH_COOLDOWN_MS = 1_500;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private String launcherPackage;

    private long eventCursor = 0;
    private long lastHandledTs = 0;
    private String lastHandledPkg = null;
    private String currentForeground = null;

    private String lastLaunchTarget = null;
    private int lastLaunchGeneration = -1;
    private long lastLaunchAt = 0;

    /** v1.3.2 (C04 / SAFE-02): bounded containment for a lock screen
     *  that persistently fails to launch. Consecutive failures for one
     *  target+generation are counted; at MAX_LAUNCH_FAILURES the
     *  watcher backs off for LAUNCH_BACKOFF_MS between attempts (so a
     *  bounded per-shield lifetime can no longer combine with instant
     *  re-raises into an unbounded shield loop in front of the user),
     *  and the owner gets ONE protection-health warning per failure
     *  episode (notification + history). The episode is keyed by
     *  target+generation and closes when the lock screen is confirmed
     *  available for that target+generation (see below), never merely
     *  because some Activity transitioned.
     *
     *  v1.3.3 (Dot Round 10, C04): "failure" means the authentication
     *  Activity actually failed to BECOME AVAILABLE — v1.3.2 counted a
     *  launch as successful whenever startActivity() returned without
     *  throwing and reset the episode on the spot, but Android can
     *  silently block a background launch without any exception, so a
     *  blocked launch read as success forever: shield up, 15 s
     *  failsafe, re-raise, "success", repeat — no count, no backoff,
     *  no warning. Now every dispatch records a pending-appearance
     *  slot (target + generation + dispatch time). LockActivity
     *  confirms the appearance when it resumes ({@link
     *  #noteAuthAppeared}); if no appearance lands within
     *  AUTH_APPEARANCE_TIMEOUT_MS — the same 15 s the shield's
     *  failsafe uses — the launch is fed to the SAME failure counter
     *  as a thrown exception, by whichever observes the timeout first:
     *  the shield's failsafe report ({@link #noteAuthMissing}) or the
     *  watcher's own deadline check in tick() (which also covers the
     *  shield-disabled configuration). The slot is the dedupe token:
     *  the first observer consumes it, so one dead launch is counted
     *  exactly once. While a slot is outstanding for the foreground
     *  target+generation the watcher does NOT re-dispatch — restarting
     *  the appearance clock on every cooldown expiry would postpone
     *  failure detection indefinitely. */
    private static final int MAX_LAUNCH_FAILURES = 3;
    private static final long LAUNCH_BACKOFF_MS = 60_000;
    private static final long AUTH_APPEARANCE_TIMEOUT_MS = 15_000;
    private static final String HEALTH_CHANNEL_ID = "protection_health";
    private static final int HEALTH_NOTIFICATION_ID = 1002;
    private String launchFailTarget = null;
    private int launchFailGeneration = -1;
    private int launchFailCount = 0;
    private long launchBackoffUntilElapsed = 0;
    private boolean healthWarningPosted = false;
    /** The outstanding lock-screen launch awaiting confirmed
     *  appearance (v1.3.3, C04); null when no launch is in flight. */
    private String pendingAuthTarget = null;
    private int pendingAuthGeneration = -1;
    private long pendingAuthLaunchedAtElapsed = 0;
    /** The running watcher instance, for the appearance notes that
     *  LockActivity / ShieldActivity deliver (same process, main
     *  thread — activity lifecycles and this service's handler alike).
     *  Null while no watcher runs: a note then has no episode to feed
     *  and is dropped. */
    private static LockWatchService activeInstance = null;

    /** v1.3.0: previous positively-identified foreground package, for
     *  foreground-switch handling (immediate unlock duration). */
    private String previousForeground = null;
    /** Previous tick's trust state, for the trust-loss lock (v1.3.1). */
    private boolean prevEvalTrusted = false;
    /** v1.3.0: the last package we launched a lock for that is still
     *  locked — the Recents-cover target when the user browses Recents
     *  or the launcher while it is locked. */
    private String lastLockedForeground = null;
    /** The package the Recents cover has SETTLED for in its current
     *  locked episode: the cover was already raised once for it, or
     *  its gate was dismissed by the user without an unlock (see
     *  noteGateDismissed). While a target is settled, the cover never
     *  raises for it again.
     *
     *  v1.3.4 — this marker replaces v1.3.0–v1.3.3's
     *  lastCoverGeneration, which keyed the one-shot to
     *  Session.generation(). The generation bumps on EVERY screen-off
     *  (Session.lock() in the screen-off receiver), so the one-shot
     *  re-armed on every power cycle: back out of a gate to the
     *  launcher and the cover slammed its black shield (icon + name +
     *  "Locked") over the Home screen; turn the phone off and on and
     *  it slammed again on the next unlock — every cycle, until a
     *  phone restart killed this process and its in-memory state
     *  (Chris's field reports, Dec 28, 2026 — the morning "phantom
     *  Muse locked screen" and the back-out report are this one
     *  state machine). The settled marker is therefore keyed to the
     *  EPISODE, never to the generation: it clears only when the
     *  episode truly moves on — a fresh gate dispatch for the target
     *  (which re-arms the cover; that gate's own dismissal settles it
     *  again), the target's unlock, or the target leaving effective
     *  protection. Screen-off/on and other generation bumps never
     *  touch it. */
    private String coverSettledTarget = null;
    /** v1.3.5: the dismissal record — the target whose gate was
     *  dismissed without an unlock (stamped by onGateDismissed, from
     *  either LockActivity's report or the foreground-loss settlement
     *  in tick), and when. ShieldActivity consults it
     *  (wasGateDismissedSince): a shield raised BEFORE the dismissal
     *  belongs to a dead episode and retires itself at its next
     *  self-check instead of sitting over the launcher/Recents.
     *  Cleared at every fresh gate dispatch, so a dismissal from an
     *  older episode can never touch a new one. */
    private String gateDismissedTarget = null;
    private long gateDismissedAtElapsed = 0;
    /** v1.3.5: the target whose gate has actually APPEARED for the
     *  current episode (set by onAuthAppeared). The foreground-loss
     *  settlement in tick keys on it: a gate the user SAW and then
     *  left — by any route, including ones that never tear the
     *  activity down — is a bail-out and settles the episode. A gate
     *  that never appeared (silently blocked launch) does NOT settle
     *  this way: its episode keeps the v1.3.0 Recents cover and the
     *  C04 appearance-deadline accounting, exactly as before.
     *  Cleared at every fresh gate dispatch. */
    private String gateAppearedTarget = null;
    /** v1.3.0: profile/context evaluation cache (the Wi-Fi/Bluetooth
     *  queries must not run at poll rate). */
    private Profiles.Evaluation cachedEvaluation = null;
    private long cachedEvaluationAt = 0;

    private boolean receiverRegistered = false;

    private final BroadcastReceiver screenOffReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())
                    && Prefs.lockOnScreenOff(LockWatchService.this)) {
                // Bumps the session generation too, so any biometric callback
                // still in flight from before the screen-off cannot unlock.
                Session.lock();
                lastLaunchTarget = null;
            }
        }
    };

    private int consecutiveTickFailures = 0;
    private int tickCount = 0;

    /** Unique id of THIS watcher instance (v1.2): stamped with every
     *  heartbeat so the UI can tell this watcher's stamps from a previous
     *  instance's, and cleared when this instance stops. */
    private final long watcherInstanceId =
            System.nanoTime() ^ (SystemClock.elapsedRealtime() << 1);

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            // The service's own async error boundary: an exception inside a
            // Handler runnable would otherwise kill the whole process. The
            // watcher fails soft (skip this poll); if polling fails
            // persistently, stop cleanly instead of spinning in an error
            // loop — the UI's heartbeat check will show the watcher as not
            // running, which is the truth.
            try {
                tick();
                consecutiveTickFailures = 0;
                if (++tickCount % 40 == 0) { // ~every 10 s at 250 ms polling
                    Prefs.stampWatcherHeartbeat(LockWatchService.this, watcherInstanceId);
                }
            } catch (Exception e) {
                if (++consecutiveTickFailures >= 50) {
                    stopSelf();
                    return;
                }
            }
            handler.postDelayed(this, POLL_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this; // v1.3.3 (C04): appearance-note target
        StartupTrace.mark(this, "SVC_00 watcher created");
        createChannel();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, buildNotification());
            }
        } catch (Exception e) {
            // Foreground-service start rejected on this build (specialUse
            // type enforcement / start restrictions). Fail soft: stop the
            // watcher instead of crashing the process. Protection resumes
            // the next time the user opens Cassidy Lock and toggles it on.
            stopSelf();
            return;
        }
        StartupTrace.mark(this, "SVC_01 watcher in foreground");

        // ACTION_SCREEN_OFF cannot be manifest-registered; register
        // dynamically and explicitly not-exported.
        try {
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            ContextCompat.registerReceiver(this, screenOffReceiver, filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED);
            receiverRegistered = true;
        } catch (Exception e) {
            // Without the screen-off receiver the session rule can't be
            // enforced; stop rather than run half-configured.
            stopSelf();
            return;
        }

        eventCursor = System.currentTimeMillis();
        Prefs.stampWatcherHeartbeat(this, watcherInstanceId);
        handler.post(poll);
        StartupTrace.mark(this, "SVC_02 polling started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            boolean pauseAction = intent != null
                    && ACTION_PAUSE.equals(intent.getAction());
            if (pauseAction) {
                // Emergency escape hatch, reachable from the notification shade
                // without opening the app or authenticating.
                Prefs.pauseProtection(this, PAUSE_MINUTES);
                // v1.2.1 (Dot Round 4): pausing invalidates outstanding
                // authentication requests — a prompt completing during the
                // pause must not bank an unlock that outlives it.
                Session.cancelAllPending();
                // v1.3.3 (C04): an outstanding launch is moot the moment
                // the owner suspends protection — drop its appearance
                // slot uncounted, so the appearance deadline can't fire
                // a failure for a launch the pause deliberately retired.
                pendingAuthTarget = null;
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.notify(NOTIFICATION_ID, buildNotification());
                }
                return START_STICKY;
            }
            if (intent != null && ACTION_LOCK_NOW.equals(intent.getAction())) {
                // v1.3.0 "Lock all now": every per-app session dies, the
                // admin gate is invalidated too, and the cooldown is
                // reset so the current foreground app (if protected) is
                // re-gated on the forced tick below, not 1.5 s later.
                // v1.3.1 (Dot Round 7 §3): Lock-all-now also temporarily
                // overrides an active trust profile for its context —
                // without this, "lock all" under trust locked nothing.
                Profiles.noteLockAllNow(this);
                Session.lock();
                AppGate.invalidate(this);
                lastLaunchTarget = null;
                lastLockedForeground = null;
                gateAppearedTarget = null; // v1.3.5: no episode survives a lock-all
                handler.post(() -> {
                    try {
                        tick();
                    } catch (Exception ignored) {
                    }
                });
                if (!Prefs.protectionEnabled(this)) {
                    stopSelf();
                    return START_NOT_STICKY;
                }
                return START_STICKY;
            }
            if (intent != null && ACTION_RECHECK.equals(intent.getAction())) {
                // v1.3.0: accessibility-detector poke — evaluate right
                // now. Self-validation below still applies: a recheck
                // with protection off stops the service as usual.
                handler.post(() -> {
                    try {
                        tick();
                    } catch (Exception ignored) {
                    }
                });
            }
            // Self-validation (the service does not trust that whoever
            // started it checked): a plain start while protection is OFF is
            // a stray start (stale sticky restart, boot race) — stop instead
            // of running unrequested. Watcher starts belong to the visible
            // Enable Protection flow (or BootReceiver, which checks too).
            if (!Prefs.protectionEnabled(this)) {
                stopSelf();
                return START_NOT_STICKY;
            }
            return START_STICKY;
        } catch (Exception e) {
            // The service's own boundary: a launcher-side catch can never
            // see an exception thrown here, so this method defends itself.
            stopSelf();
            return START_NOT_STICKY;
        }
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) {
            activeInstance = null;
        }
        handler.removeCallbacks(poll);
        // v1.2 (Dot Round 2 qualification ii): a stopping watcher expires
        // its heartbeat immediately instead of leaving a "running" claim
        // behind for the UI to believe.
        Prefs.clearWatcherHeartbeat(this);
        if (receiverRegistered) {
            try {
                unregisterReceiver(screenOffReceiver);
            } catch (Exception ignored) {
            }
            receiverRegistered = false;
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** Profile/context evaluation, cached ~2 s (SSID/Bluetooth queries
     *  are far too heavy for the 250 ms poll). */
    private Profiles.Evaluation evaluation() {
        long now = SystemClock.elapsedRealtime();
        if (cachedEvaluation == null || now - cachedEvaluationAt > 2_000) {
            cachedEvaluation = Profiles.evaluate(this);
            cachedEvaluationAt = now;
        }
        return cachedEvaluation;
    }

    private void tick() {
        String fg = pollForeground();
        if (fg != null) {
            currentForeground = fg;
        }
        // fg == null means "uncertain" (no fresh events / query failed):
        // keep the last known foreground and, per the fail-open rule, only
        // act on positive identification of a protected app.
        if (currentForeground == null) return;

        // v1.3.0 — foreground-switch bookkeeping, before any gating
        // decision: the "immediate" unlock duration means an unlock dies
        // the moment its app leaves the foreground.
        if (previousForeground != null && !previousForeground.equals(currentForeground)) {
            if (Prefs.unlockDuration(this) == Prefs.DURATION_IMMEDIATE
                    && Session.isUnlocked(previousForeground)) {
                Session.lockPackage(previousForeground);
            }
        }
        if (fg != null) {
            previousForeground = currentForeground;
        }

        if (!Prefs.protectionEnabled(this)) return;
        if (Prefs.isPaused(this)) return;

        Profiles.Evaluation eval = evaluation();

        // v1.3.5 — foreground-loss settlement, BEFORE the Recents
        // cover below: if the gate for the current episode was seen
        // (gateAppearedTarget) and the foreground is now NEITHER the
        // target NOR this app's own gate/shield, the episode ended
        // without an unlock by a route that never tore the gate down
        // — Chris's recorded escape (Dec 28, 2026): cancel the prompt
        // with Back, press Home from the gate's retry state; the gate
        // is stopped, not destroyed. LockActivity's onStop report is
        // the primary dismissal signal; this is the lifecycle-
        // independent net for the same event, keyed on what the
        // watcher itself can see. It funnels into the same settle +
        // dismissal stamp as the activity's note. A gate that never
        // appeared does not settle here (its pending appearance slot
        // is also still outstanding, which independently blocks this):
        // a silently blocked launch keeps the cover + C04 accounting.
        // An unlocked target does not settle either — its cover state
        // is cleared by the cover block's own else-branch.
        if (lastLockedForeground != null
                && lastLockedForeground.equals(gateAppearedTarget)
                && !lastLockedForeground.equals(coverSettledTarget)
                && pendingAuthTarget == null
                && !Session.isUnlocked(this, lastLockedForeground)
                && !currentForeground.equals(lastLockedForeground)
                && !currentForeground.equals(getPackageName())) {
            onGateDismissed(lastLockedForeground);
        }

        // v1.3.1 (M02/M03): losing a trusted context ends every session
        // granted while trust was active — no lingering trust after the
        // network/device disconnects or the profile deactivates. (The
        // policy revision changes with the evaluation too, which
        // independently invalidates sessions; this explicit lock keeps
        // the guarantee even against a future missed revision input.)
        if (prevEvalTrusted && !eval.trusted) {
            Session.lock();
        }
        prevEvalTrusted = eval.trusted;

        // v1.3.0 — Recents preview cover: while a still-locked protected
        // app is the last thing we gated, browsing the launcher/Recents
        // raises its shield, so the live preview is covered. (The
        // system's static per-task thumbnail is drawn by the OS and is
        // beyond any non-system locker's reach — see the update report.)
        // The cover is raised ONCE per locked episode: without that,
        // backing out of the shield to Home (launcher in front again)
        // would re-raise it in a loop and trap the user.
        // v1.3.4: the one-shot is the episode-keyed coverSettledTarget,
        // NOT the session generation — the generation bumps on every
        // screen-off, and keying the shot to it re-armed the cover on
        // every power cycle, so the black shield reappeared over the
        // launcher on every unlock until the phone was restarted
        // (Chris, Dec 28, 2026). A gate the user BAILED OUT of settles
        // the cover too (noteGateDismissed): backing out to Home is a
        // deliberate landing, and the cover must never slam over it.
        // v1.3.5: "bail-out" now includes leaving the gate by HOME —
        // v1.3.4's device-test expectation that Home from the lock
        // screen could still raise the cover once is RETIRED by
        // Chris's field verdict: the gate leaving the foreground
        // without an unlock settles the episode (LockActivity.onStop
        // report + the foreground-loss settlement above), wherever the
        // user lands. The cover's remaining legitimate case is the
        // episode whose gate never appeared at all (blocked launch).
        if (Prefs.recentsCoverEnabled(this) && Prefs.shieldEnabled(this)
                && lastLockedForeground != null
                && !lastLockedForeground.equals(coverSettledTarget)
                && (currentForeground.equals(launcherPackage())
                    || "com.android.systemui".equals(currentForeground))) {
            String target = lastLockedForeground;
            if (!Session.isUnlocked(this, target)
                    && eval.effectiveProtected.contains(target)
                    && !Prefs.isExcluded(this, target)
                    && !eval.trusted) {
                coverSettledTarget = target;
                launchShield(target);
            } else {
                lastLockedForeground = null;
                if (target.equals(coverSettledTarget)) {
                    coverSettledTarget = null;
                }
            }
        }

        // v1.3.0 — an active trust profile (schedule + place) suspends
        // all gating, exactly like a context-aware pause.
        if (eval.trusted) return;
        if (isNeverLocked(currentForeground)) return;
        if (Prefs.isExcluded(this, currentForeground)) return;
        if (!eval.effectiveProtected.contains(currentForeground)) return;

        // v1.3.0 — optional inactivity timeout (Dot): an unlocked
        // protected app that has been in continuous use past the limit
        // locks again and re-authenticates, even mid-session.
        if (Session.isUnlocked(this, currentForeground)) {
            // v1.3.7 (Chris's field report, Dec 29, 2026): the
            // foreground app is open under a live unlock session — he
            // is reading its notifications in the app itself, so any
            // returned copies of them still sitting in the shade are
            // redundant and are retired now. Without this, a returned
            // copy lingered as if unread after he had read the
            // original in-app (his workaround was swiping the shade
            // clear by hand). Copies for apps he never opens are not
            // touched — they stay in the shade (nothing-lost).
            NotificationGuardService.cancelReturnedCopies(this, currentForeground);
            int inactivity = Prefs.inactivityMinutes(this);
            if (inactivity > 0) {
                long unlockedAt = Session.unlockedAtElapsed(currentForeground);
                if (unlockedAt > 0
                        && SystemClock.elapsedRealtime() - unlockedAt >= inactivity * 60_000L) {
                    Session.lockPackage(currentForeground);
                } else {
                    return; // still within its unlocked allowance
                }
            } else {
                // v1.2 per-app sessions: only THIS foreground app's own
                // unlock counts. An unlock earned in another protected
                // app does not carry over.
                return;
            }
        }

        // Never fight the phone's own keyguard, and never launch while the
        // screen is off — re-evaluate once the user is back in.
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null || !pm.isInteractive()) return;
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isDeviceLocked()) return;

        int gen = Session.generation();
        long now = System.currentTimeMillis();
        if (currentForeground.equals(lastLaunchTarget)
                && gen == lastLaunchGeneration
                && now - lastLaunchAt < LAUNCH_COOLDOWN_MS) {
            return;
        }
        // v1.3.3 (C04): appearance bookkeeping for an outstanding
        // launch, before any new dispatch decision. A launch whose
        // generation has been superseded (lock-all, screen-off, policy
        // mutation) is moot — drop its slot uncounted. A launch still
        // outstanding for exactly this target+generation blocks
        // re-dispatch until its appearance window closes (below).
        if (pendingAuthTarget != null && pendingAuthGeneration != gen) {
            pendingAuthTarget = null;
        }
        if (pendingAuthTarget != null
                && pendingAuthTarget.equals(currentForeground)
                && SystemClock.elapsedRealtime() - pendingAuthLaunchedAtElapsed
                        >= AUTH_APPEARANCE_TIMEOUT_MS) {
            // The deadline passed with the target still in front and
            // no appearance: the auth Activity never became available
            // (silently blocked background launch). Count it exactly
            // like a thrown failure. The shield's failsafe usually
            // reports this first via noteAuthMissing; the pending slot
            // dedupes the two observers.
            onAuthMissing(pendingAuthTarget, pendingAuthGeneration);
        }
        if (pendingAuthTarget != null
                && pendingAuthTarget.equals(currentForeground)
                && pendingAuthGeneration == gen) {
            return; // still within its appearance window — wait for it
        }
        // v1.3.2 (C04): persistent-launch-failure backoff. The target
        // acted on here is always the positively identified current
        // foreground (pollForeground only advances currentForeground on
        // a real ACTIVITY_RESUMED), so a re-presentation after a shield
        // timeout is verified against the actual foreground first —
        // and if launches keep failing, this gate stops the watcher
        // from re-raising shield + lock at cooldown rate forever.
        long nowElapsed = SystemClock.elapsedRealtime();
        if (currentForeground.equals(launchFailTarget)
                && gen == launchFailGeneration
                && nowElapsed < launchBackoffUntilElapsed) {
            return;
        }
        lastLaunchTarget = currentForeground;
        lastLaunchGeneration = gen;
        lastLaunchAt = now;
        lastLockedForeground = currentForeground;
        // v1.3.4: a fresh gate episode re-arms the Recents cover for
        // this target (a cover raise settles it again, and so does a
        // bail-out of this gate — see noteGateDismissed). Without the
        // re-arm, a cover settled by an earlier episode would stay
        // settled across a genuinely new gating.
        coverSettledTarget = null;
        // v1.3.5: the new episode also starts with a clean dismissal
        // record and no gate appearance — a dismissal stamped by an
        // older episode must never retire this episode's shield, and
        // the foreground-loss settlement must not treat a gate from
        // an older episode as this one's.
        gateDismissedTarget = null;
        gateDismissedAtElapsed = 0;
        gateAppearedTarget = null;

        // v1.3.0 — instant lock shield first (an opaque cover with no
        // auth machinery, up within this same tick), then the lock
        // screen itself takes over in front of it.
        if (Prefs.shieldEnabled(this)) {
            launchShield(currentForeground);
        }
        Intent lock = new Intent(this, LockActivity.class);
        lock.putExtra(LockActivity.EXTRA_PACKAGE, currentForeground);
        lock.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        boolean launched;
        try {
            startActivity(lock);
            launched = true;
        } catch (Exception ignored) {
            // Fail open for THIS attempt — but count it (below): a
            // persistent failure must degrade honestly, not loop.
            launched = false;
        }
        if (launched) {
            // v1.3.3 (C04): dispatch is NOT success — Android can
            // silently block a background launch without throwing.
            // Record the pending appearance; the failure episode for
            // this target+generation closes only when LockActivity
            // actually resumes (noteAuthAppeared), and this launch
            // feeds the failure counter if it never does (the shield
            // failsafe report, or the deadline check above).
            pendingAuthTarget = currentForeground;
            pendingAuthGeneration = gen;
            pendingAuthLaunchedAtElapsed = SystemClock.elapsedRealtime();
        } else {
            if (currentForeground.equals(pendingAuthTarget)
                    && gen == pendingAuthGeneration) {
                pendingAuthTarget = null;
            }
            feedLaunchFailure(currentForeground, gen);
        }
    }

    /** v1.3.3 (C04): LockActivity reports that it actually became
     *  available (its onResume). This confirmation — not the dispatch
     *  — is what closes a failure episode: the outstanding launch's
     *  appearance slot is consumed as a success, and an episode keyed
     *  to the same target+generation is reset. Delivered by the
     *  activity itself (same process, main thread); dropped when no
     *  watcher is running. */
    public static void noteAuthAppeared(String pkg, int generation) {
        LockWatchService s = activeInstance;
        if (s != null) {
            s.onAuthAppeared(pkg, generation);
        }
    }

    /** v1.3.4: LockActivity reports that its gate was torn down
     *  WITHOUT an unlock — the user backed out of the prompt (Back
     *  goes Home by design, never into the locked app), or the screen
     *  was otherwise dismissed while the target stayed locked. That
     *  bail-out is a deliberate landing on the launcher, and the
     *  Recents cover must not slam its black shield over the screen
     *  the user just chose — nor, as the generation-keyed one-shot
     *  did in v1.3.0–v1.3.3, over every later phone unlock until a
     *  restart. The dismissal therefore SETTLES the cover for this
     *  target's locked episode (see coverSettledTarget): no cover
     *  raise until the target's next real gate dispatch re-arms it.
     *  The lock itself is untouched — the target stays locked and is
     *  gated normally, with a working prompt, on its next open.
     *  Delivered by the activity itself (same process, main thread);
     *  dropped when no watcher is running (no cover state exists
     *  then either).
     *
     *  v1.3.5: LockActivity now reports from onStop as well as
     *  onDestroy — leaving the foreground (Home from the retry
     *  state, Recents, app switch) stops the gate without tearing
     *  it down, and v1.3.4's destroy-only note never landed on
     *  Chris's actual escape route. The report is idempotent; the
     *  watcher's own foreground-loss settlement in tick() funnels
     *  into the same onGateDismissed as a second, lifecycle-
     *  independent signal. */
    public static void noteGateDismissed(String pkg) {
        LockWatchService s = activeInstance;
        if (s != null) {
            s.onGateDismissed(pkg);
        }
    }

    private void onGateDismissed(String pkg) {
        if (pkg == null) return;
        if (pkg.equals(lastLockedForeground)) {
            coverSettledTarget = pkg;
            // v1.3.5: stamp the dismissal so any shield raised for
            // this episode before the bail-out can retire itself
            // (ShieldActivity consults wasGateDismissedSince) — the
            // settle alone only stops FUTURE raises; a shield already
            // alive from this episode (e.g. the dispatch shield
            // sitting behind the gate the user just left) must not
            // outlive the episode either.
            gateDismissedTarget = pkg;
            gateDismissedAtElapsed = SystemClock.elapsedRealtime();
        }
    }

    /** v1.3.5: was {@code pkg}'s gate dismissed (bailed out of)
     *  at or after {@code sinceElapsed}? ShieldActivity asks this
     *  with its own raise time: a shield raised BEFORE the dismissal
     *  belongs to the dead episode and finishes itself at its next
     *  self-check. A shield raised after the dismissal belongs to a
     *  newer episode — its dispatch cleared the record, and the
     *  timestamp comparison independently refuses the stale record.
     *  False when no watcher is running: the shield's other
     *  legitimate ends and its 15 s failsafe still bound it then. */
    public static boolean wasGateDismissedSince(String pkg, long sinceElapsed) {
        LockWatchService s = activeInstance;
        return s != null && pkg != null && sinceElapsed > 0
                && pkg.equals(s.gateDismissedTarget)
                && s.gateDismissedAtElapsed >= sinceElapsed;
    }

    /** v1.3.3 (C04): ShieldActivity's 15 s failsafe reports that the
     *  shield sat in front for the full window and the authentication
     *  Activity never took over. Feeds the SAME failure counter as a
     *  thrown launch exception — but only when a launch is actually
     *  outstanding for that target+generation (the pending slot is the
     *  dedupe token against the watcher's own deadline check, and a
     *  Recents-cover shield, which launches no auth Activity, has no
     *  slot to match and is ignored). */
    public static void noteAuthMissing(String pkg, int generation) {
        LockWatchService s = activeInstance;
        if (s != null) {
            s.onAuthMissing(pkg, generation);
        }
    }

    private void onAuthAppeared(String pkg, int generation) {
        if (pkg == null) return;
        // v1.3.5: remember that a gate was actually SEEN for the
        // current episode — the foreground-loss settlement in tick()
        // keys the bail-out settle on this, and only on this (a gate
        // that never appeared settles nothing).
        if (pkg.equals(lastLockedForeground) || pkg.equals(pendingAuthTarget)) {
            gateAppearedTarget = pkg;
        }
        if (pkg.equals(pendingAuthTarget) && generation == pendingAuthGeneration) {
            pendingAuthTarget = null; // appearance confirmed: success
        }
        if (pkg.equals(launchFailTarget) && generation == launchFailGeneration) {
            launchFailTarget = null;
            launchFailGeneration = -1;
            launchFailCount = 0;
            launchBackoffUntilElapsed = 0;
            healthWarningPosted = false;
        }
    }

    private void onAuthMissing(String pkg, int generation) {
        if (pkg == null) return;
        if (!pkg.equals(pendingAuthTarget) || generation != pendingAuthGeneration) {
            return; // not the outstanding launch — already resolved
        }
        pendingAuthTarget = null;
        feedLaunchFailure(pkg, generation);
    }

    /** Count one lock-screen launch failure for (target, generation):
     *  at MAX_LAUNCH_FAILURES consecutive failures the watcher backs
     *  off for LAUNCH_BACKOFF_MS and posts ONE protection-health
     *  warning per episode (v1.3.2, C04 / SAFE-02). The episode state
     *  lives here in the watcher — ShieldActivity and LockActivity
     *  transitions never write it; only a counted failure (this
     *  method) and a confirmed appearance (onAuthAppeared) change it,
     *  so the backoff survives the shield's own lifecycle untouched. */
    private void feedLaunchFailure(String target, int generation) {
        if (!target.equals(launchFailTarget) || generation != launchFailGeneration) {
            launchFailTarget = target;
            launchFailGeneration = generation;
            launchFailCount = 0;
            healthWarningPosted = false;
        }
        launchFailCount++;
        if (launchFailCount >= MAX_LAUNCH_FAILURES) {
            launchBackoffUntilElapsed =
                    SystemClock.elapsedRealtime() + LAUNCH_BACKOFF_MS;
            if (!healthWarningPosted) {
                healthWarningPosted = true;
                postProtectionHealthWarning(target);
            }
        }
    }

    /** v1.3.2 (C04): a persistent lock-launch failure is surfaced
     *  honestly — a notification the owner can act on, plus a history
     *  entry — instead of the watcher silently retrying forever. The
     *  shield itself always keeps its Back → Home escape and its 15 s
     *  failsafe, and Settings / the launcher / recovery are essential
     *  packages the watcher never gates, so a failure episode can
     *  never trap the owner out of the tools that fix it. */
    private void postProtectionHealthWarning(String pkg) {
        HistoryLog.record(this, HistoryLog.PROTECTION_WARNING, pkg,
                "Lock screen could not open after repeated attempts");
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel channel = new NotificationChannel(
                    HEALTH_CHANNEL_ID, "Protection health",
                    NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription(
                    "Warnings when Cassidy Lock cannot protect as configured.");
            nm.createNotificationChannel(channel);
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new NotificationCompat.Builder(this, HEALTH_CHANNEL_ID)
                    .setContentTitle("Cassidy Lock protection problem")
                    .setContentText("The lock screen couldn't open for a protected app "
                            + "after repeated tries. Protection is degraded — tap to "
                            + "open Cassidy Lock and check the watcher.")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            nm.notify(HEALTH_NOTIFICATION_ID, n);
        } catch (Exception ignored) {
        }
    }

    private void launchShield(String target) {
        Intent shield = new Intent(this, ShieldActivity.class);
        shield.putExtra(ShieldActivity.EXTRA_PACKAGE, target);
        shield.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(shield);
        } catch (Exception ignored) {
            // Fail open, same as the lock launch.
        }
    }

    /**
     * Incremental usage-events read: query from (cursor - overlap) to now,
     * walk ACTIVITY_RESUMED / ACTIVITY_PAUSED in order, dedupe against the
     * last handled (timestamp, package). Returns the newest foreground
     * package seen this poll, or null when nothing new / query unavailable.
     */
    private String pollForeground() {
        UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return null;
        long now = System.currentTimeMillis();
        UsageEvents events;
        try {
            events = usm.queryEvents(Math.max(0, eventCursor - OVERLAP_MS), now);
        } catch (Exception e) {
            return null;
        }
        if (events == null) return null;
        eventCursor = now;

        UsageEvents.Event event = new UsageEvents.Event();
        String newest = null;
        while (events.hasNextEvent()) {
            events.getNextEvent(event);
            int type = event.getEventType();
            if (type != UsageEvents.Event.ACTIVITY_RESUMED
                    && type != UsageEvents.Event.ACTIVITY_PAUSED) {
                continue;
            }
            long ts = event.getTimeStamp();
            String pkg = event.getPackageName();
            if (pkg == null) continue;
            if (ts < lastHandledTs || (ts == lastHandledTs && pkg.equals(lastHandledPkg))) {
                continue; // overlap duplicate
            }
            lastHandledTs = ts;
            lastHandledPkg = pkg;
            if (type == UsageEvents.Event.ACTIVITY_RESUMED) {
                newest = pkg;
            }
        }
        return newest;
    }

    /**
     * Hardcoded exclusions: these packages can never be locked, no matter
     * what ends up in the protected list — locking any of them could trap
     * the user outside Settings, the dialer, or the launcher itself.
     * v1.3.1: the set itself now lives in {@link Profiles#isEssential} —
     * Dot Round 7's precedence makes essential system exclusions step 1
     * and non-overridable, shared identically by the lock path, the
     * shield path, and the notification-hold path.
     */
    private boolean isNeverLocked(String pkg) {
        return Profiles.isEssential(this, pkg);
    }

    private String launcherPackage() {
        if (launcherPackage == null) {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri =
                    getPackageManager().resolveActivity(home, 0);
            if (ri != null && ri.activityInfo != null) {
                launcherPackage = ri.activityInfo.packageName;
            }
        }
        return launcherPackage;
    }

    private Notification buildNotification() {
        Intent pauseIntent = new Intent(this, LockWatchService.class);
        pauseIntent.setAction(ACTION_PAUSE);
        PendingIntent pausePending = PendingIntent.getService(this, 0, pauseIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        // v1.3.0: "Lock now" — Dot's Lock Now suggestion, also on the
        // main screen and the Quick Settings tile.
        Intent lockNowIntent = new Intent(this, LockWatchService.class);
        lockNowIntent.setAction(ACTION_LOCK_NOW);
        PendingIntent lockNowPending = PendingIntent.getService(this, 1, lockNowIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String text = Prefs.isPaused(this)
                ? "Paused — tap Pause again to extend."
                : "Protecting your chosen apps.";
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Cassidy Lock")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setOngoing(true);
        if (!Prefs.isPaused(this)) {
            b.addAction(0, "Pause " + PAUSE_MINUTES + " min", pausePending);
            b.addAction(0, "Lock now", lockNowPending);
        }
        return b.build();
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Cassidy Lock protection", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
        }
    }
}
