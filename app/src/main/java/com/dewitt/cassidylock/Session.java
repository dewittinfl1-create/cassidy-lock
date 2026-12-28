package com.dewitt.cassidylock;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory unlock sessions — PER PROTECTED APP (v1.2).
 *
 * v1/v1.1 had a single global session: authenticate once and every
 * protected app stayed unlocked until the screen turned off. Chris's
 * requirement on device-testing v1.1: each protected app is locked
 * INDIVIDUALLY. Authenticating for app X unlocks only app X; opening a
 * different protected app Y demands its own authentication.
 *
 * State: package name → unlock record (the monotonic time it was
 * unlocked, and the session generation it belongs to). Kept in memory
 * only: a process/service restart safely defaults to everything locked.
 *
 * The generation counter guards against stale authentication callbacks:
 * every lock() bumps the generation, and an unlock attempt carrying an
 * older generation (e.g. a biometric callback that lands after the
 * screen turned off) is refused, so it cannot resurrect a session that
 * should be locked.
 *
 * v1.2.1 (Dot Round 4, mandatory pre-install check 2) — PENDING requests:
 * the generation counter alone could not invalidate an authentication
 * that was still IN FLIGHT for one package. Sequence that used to slip
 * through: prompt opens for X → X is deselected → X is reselected → the
 * original prompt's success callback lands and unlocks X, even though
 * the authentication began under a selection state that no longer
 * exists. So arming the lock screen now registers a PENDING request
 * (a unique request id) for the target package, and a completion is
 * honoured only if it presents that exact id while the generation is
 * still current. Deselecting a package (lockPackage), locking
 * everything (lock), or engaging Pause (cancelAllPending) cancels the
 * pending request, so a late callback has nothing to complete against.
 * Callers additionally re-check the package's current protection state
 * at completion time (see LockActivity). All check-and-set sequences
 * run under one lock so a generation change and a session write can
 * never interleave.
 *
 * v1.3.0 — UNLOCK DURATION + LISTENERS:
 * The lifetime of an unlock is now a user policy (Prefs.unlockDuration):
 * until screen off (the original rule), a number of minutes, or
 * "immediate" (dies when the app leaves the foreground — enforced by the
 * watcher, which lockPackage()s the previous foreground app on a switch).
 * {@link #isUnlocked(Context, String)} applies the minutes expiry; the
 * screen-off rule is still enforced by the watcher's screen-off receiver
 * calling {@link #lock()} whenever the user keeps that setting on.
 * Registered {@link Listener}s are told about unlocks and locks so the
 * notification guard can hold/release a package's notifications in step
 * with its lock state.
 *
 * v1.3.1 (Dot Round 7, M01 + M02 / AUTH-01 + AUTH-02) — POLICY REVISION:
 * v1.3.0's sessions and pending requests were bound to a request id and
 * a generation, but NOT to the policy they were created under: change a
 * lock method, a duration, an exclusion, a profile, or a credential
 * while a session lived (or a prompt was outstanding) and the old grant
 * still satisfied the new, possibly stronger, policy. Now every unlock
 * record and every pending request carries the POLICY REVISION it was
 * created under — a hash of every policy input (default + per-app
 * methods, duration, inactivity timeout, screen-off rule, protection
 * toggle, protected set, exclusion set, the live profile/trust
 * evaluation, and both credential verifiers). {@link #isUnlocked} and
 * {@link #unlock} refuse anything whose revision no longer matches the
 * current one, so ANY effective policy change invalidates affected
 * sessions and outstanding requests by construction — including a
 * method change landing mid-prompt and a credential replacement.
 *
 * v1.3.2 (Dot Round 9, C01 / AUTH-04) — PERMANENT invalidation: the
 * v1.3.1 revision was ONLY the configuration hash, so an A→B→A policy
 * reversal restored the old hash value and could revive an
 * authorization that B had invalidated (if it was never consulted
 * while B was in force). A revision is now a monotonic policy EPOCH
 * plus the full canonical fingerprint string (no 32-bit hash): every
 * observed effective change and every explicit policy mutation
 * advances the epoch, and the epoch never goes backwards — a
 * superseded revision is superseded forever, whatever values the
 * configuration later returns to. Policy mutations (the Prefs /
 * Profiles / credential setters) call {@link #notePolicyMutation},
 * which advances the epoch, kills all sessions and pending requests,
 * and invalidates the revision cache IMMEDIATELY. Completion-critical
 * validation (arming and completing a request) computes the revision
 * fresh — bypassing the 750 ms revision cache and the watcher's ~2 s
 * evaluation cache (Session always evaluates Profiles directly) — and
 * does so INSIDE the session lock, so validation and session mutation
 * are serialized.
 */
public final class Session {

    /** Sentinel: no pending authentication request. */
    public static final long NO_REQUEST = 0L;

    /** Lock-state events, for components that mirror a package's lock
     *  state (the notification guard). Callbacks fire under no lock —
     *  listeners must be quick and must not call back into Session. */
    public interface Listener {
        void onUnlock(String pkg);
        void onLockPackage(String pkg);
        void onLockAll();
    }

    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    public static void addListener(Listener listener) {
        if (listener != null && !LISTENERS.contains(listener)) {
            LISTENERS.add(listener);
        }
    }

    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    /**
     * A policy revision identity (v1.3.2, C01): a monotonic epoch plus
     * the canonical fingerprint of the configuration at that epoch.
     * Equality requires BOTH — so a configuration that returns to
     * earlier values (same fingerprint) under a later epoch is a
     * DIFFERENT revision, and grants made under the earlier epoch stay
     * dead (AUTH-04).
     */
    public static final class Revision {
        final long epoch;
        final String fingerprint;

        Revision(long epoch, String fingerprint) {
            this.epoch = epoch;
            this.fingerprint = fingerprint;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Revision)) return false;
            Revision other = (Revision) o;
            return epoch == other.epoch && fingerprint.equals(other.fingerprint);
        }

        @Override
        public int hashCode() {
            return (int) (epoch * 31) + fingerprint.hashCode();
        }
    }

    private static final class UnlockRecord {
        final long unlockedAtElapsed;
        final int generation;
        /** Policy revision this unlock was granted under (v1.3.1). */
        final Revision revision;

        UnlockRecord(long unlockedAtElapsed, int generation, Revision revision) {
            this.unlockedAtElapsed = unlockedAtElapsed;
            this.generation = generation;
            this.revision = revision;
        }
    }

    /** An armed authentication request: its id plus the policy revision
     *  it was armed under (v1.3.1). A completion must match BOTH. */
    private static final class PendingRequest {
        final long id;
        final Revision revision;

        PendingRequest(long id, Revision revision) {
            this.id = id;
            this.revision = revision;
        }
    }

    /** Serializes every check-and-set below (Dot Round 4: the set and
     *  generation changes must be atomic, not just individually
     *  thread-safe). */
    private static final Object LOCK = new Object();

    private static final Map<String, UnlockRecord> UNLOCKED = new ConcurrentHashMap<>();
    /** Package → the one authentication request currently armed for it.
     *  A completion must present its id AND have been armed under the
     *  current policy revision; cancelling removes it. */
    private static final Map<String, PendingRequest> PENDING = new ConcurrentHashMap<>();
    private static final AtomicInteger GENERATION = new AtomicInteger(0);
    private static final AtomicLong REQUEST_SEQ = new AtomicLong(0);

    private Session() {}

    /**
     * True only if THIS package has its own live unlock session,
     * IGNORING the duration policy (raw record + generation check).
     * Prefer {@link #isUnlocked(Context, String)} for gating decisions.
     */
    public static boolean isUnlocked(String pkg) {
        if (pkg == null) return false;
        synchronized (LOCK) {
            UnlockRecord r = UNLOCKED.get(pkg);
            return r != null && r.generation == GENERATION.get();
        }
    }

    /**
     * True if this package's unlock session is live UNDER the current
     * duration policy: a minutes-based unlock that has run out is
     * expired (and dropped) here. The screen-off policy returns the raw
     * state — screen-off clearing is the watcher's receiver calling
     * {@link #lock()}. The immediate policy also returns the raw state —
     * the watcher kills the record when the app leaves the foreground.
     */
    public static boolean isUnlocked(Context ctx, String pkg) {
        if (pkg == null) return false;
        synchronized (LOCK) {
            UnlockRecord r = UNLOCKED.get(pkg);
            if (r == null || r.generation != GENERATION.get()) return false;
            // v1.3.1 (M02): a session granted under an older policy
            // revision satisfies NOTHING under the current policy — any
            // effective policy change (method, duration, exclusions,
            // profiles/trust, credential replacement) kills it here.
            // v1.3.2 (C01): the comparison is epoch + fingerprint, so a
            // policy that changed away and changed BACK still kills it.
            if (!r.revision.equals(policyRevision(ctx))) {
                UNLOCKED.remove(pkg);
                return false;
            }
            int duration = Prefs.unlockDuration(ctx);
            if (duration > 0) {
                long ageMs = SystemClock.elapsedRealtime() - r.unlockedAtElapsed;
                if (ageMs >= duration * 60_000L) {
                    UNLOCKED.remove(pkg);
                    return false;
                }
            }
            return true;
        }
    }

    /** Monotonic time this package was unlocked, or 0 if it is not
     *  currently unlocked. Used by the inactivity-timeout check. */
    public static long unlockedAtElapsed(String pkg) {
        if (pkg == null) return 0;
        synchronized (LOCK) {
            UnlockRecord r = UNLOCKED.get(pkg);
            return (r != null && r.generation == GENERATION.get()) ? r.unlockedAtElapsed : 0;
        }
    }

    /** Current session generation. Capture before starting an auth flow. */
    public static int generation() {
        return GENERATION.get();
    }

    // ---- policy revision (v1.3.1; epoch-hardened v1.3.2, C01) ----

    /** The revision is recomputed from live inputs; a short cache keeps
     *  the profile engine's Wi-Fi/Bluetooth queries off the watcher's
     *  250 ms poll path. Completion-critical callers (arming and
     *  completing a request) always compute fresh. */
    private static final long REVISION_CACHE_MS = 750;
    private static volatile Revision cachedRevision = null;
    private static volatile long cachedRevisionAtElapsed = 0;

    /** Durable epoch record: the epoch is the invalidation ledger, so
     *  it is written synchronously (commit) — a policy change must not
     *  be lost to an async write racing a process death. Sessions and
     *  requests themselves are in-memory only, so the epoch only needs
     *  to be monotonic within a process lifetime; persisting it keeps
     *  it monotonic across restarts too. */
    private static final String POLICY_STORE = "policy_state";
    private static final String KEY_EPOCH = "epoch";
    private static final String KEY_FINGERPRINT = "fingerprint";
    /** In-memory copy of the epoch (-1 = not yet loaded). Authoritative
     *  for this process once loaded; only ever increases. */
    private static volatile long epochMemory = -1;

    private static SharedPreferences policyStore(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(POLICY_STORE, Context.MODE_PRIVATE);
    }

    private static long storedEpoch(Context ctx) {
        if (epochMemory < 0) {
            epochMemory = policyStore(ctx).getLong(KEY_EPOCH, 0);
        }
        return epochMemory;
    }

    /** Persist epoch (+ fingerprint, or clear it when null) synchronously. */
    private static void persistEpoch(Context ctx, long epoch, String fingerprint) {
        epochMemory = epoch;
        SharedPreferences.Editor e = policyStore(ctx).edit().putLong(KEY_EPOCH, epoch);
        if (fingerprint != null) {
            e.putString(KEY_FINGERPRINT, fingerprint);
        } else {
            e.remove(KEY_FINGERPRINT);
        }
        e.commit();
    }

    /** Current policy revision (cached for up to ~750 ms). */
    public static Revision policyRevision(Context ctx) {
        return policyRevision(ctx, false);
    }

    /**
     * The current policy revision: a monotonic epoch plus the canonical
     * fingerprint of EVERY input that decides whether and how a package
     * must authenticate right now — default and per-app lock methods,
     * unlock duration, inactivity timeout, the screen-off rule, the
     * protection toggle, the protected set, the exclusion set, the live
     * profile/trust evaluation (which covers profile
     * activation/deactivation and trusted-context gain/loss), and both
     * credential verifiers (password and recovery code — so replacing
     * either credential is a policy change).
     *
     * Reconciliation (v1.3.2, C01): when a fresh computation's
     * fingerprint differs from the last stored one, an effective policy
     * change has been OBSERVED — the epoch advances and every session
     * and pending request granted under the old revision is destroyed
     * on the spot. Because the epoch never decreases, returning the
     * configuration to its earlier values produces a NEW revision, not
     * the old one: invalidated authorizations can never revive
     * (AUTH-04). Transient changes that begin and end entirely between
     * observations cannot be detected — an inherent polling limitation
     * Dot accepted in Round 9; explicit mutations never rely on
     * observation (see {@link #notePolicyMutation}).
     */
    public static Revision policyRevision(Context ctx, boolean fresh) {
        long now = SystemClock.elapsedRealtime();
        if (!fresh && cachedRevision != null && cachedRevisionAtElapsed != 0
                && now - cachedRevisionAtElapsed < REVISION_CACHE_MS) {
            return cachedRevision;
        }
        String fingerprint = computePolicyFingerprint(ctx);
        Revision revision;
        synchronized (LOCK) {
            long epoch = storedEpoch(ctx);
            String storedFp = policyStore(ctx).getString(KEY_FINGERPRINT, null);
            if (storedFp == null) {
                // First computation ever, or the fingerprint was
                // cleared by notePolicyMutation (which already advanced
                // the epoch): record the configuration under the
                // current epoch without advancing it again.
                persistEpoch(ctx, epoch, fingerprint);
            } else if (!storedFp.equals(fingerprint)) {
                epoch = epoch + 1;
                persistEpoch(ctx, epoch, fingerprint);
                UNLOCKED.clear();
                PENDING.clear();
                GENERATION.incrementAndGet();
            }
            revision = new Revision(epoch, fingerprint);
        }
        cachedRevision = revision;
        cachedRevisionAtElapsed = now;
        return revision;
    }

    /**
     * An explicit policy mutation just happened (a Prefs / Profiles /
     * credential setter wrote a policy input). Advance the epoch NOW,
     * destroy every session and pending request, and invalidate the
     * cached revision IMMEDIATELY — a mutation must never wait for the
     * 750 ms cache or the next fresh computation to take effect, and an
     * A→B→A sequence of mutations advances the epoch twice, so nothing
     * granted under A can revive when A returns (C01 / AUTH-04).
     * Called by every setter that feeds the fingerprint.
     */
    public static void notePolicyMutation(Context ctx) {
        synchronized (LOCK) {
            persistEpoch(ctx, storedEpoch(ctx) + 1, null);
            UNLOCKED.clear();
            PENDING.clear();
            GENERATION.incrementAndGet();
        }
        cachedRevision = null;
        cachedRevisionAtElapsed = 0;
    }

    /**
     * The canonical fingerprint: every policy input, encoded
     * deterministically and UNAMBIGUOUSLY — each field is
     * length-prefixed and sets are sorted with an explicit element
     * count, so two different configurations can never encode to the
     * same string (the v1.3.1 code compared Java's 32-bit hashCode()
     * of a looser encoding, which Dot rejected in Round 9). The string
     * itself is the fingerprint; it is never logged and never leaves
     * the policy_state store.
     */
    private static String computePolicyFingerprint(Context ctx) {
        StringBuilder sb = new StringBuilder(512);
        appendField(sb, String.valueOf(Prefs.defaultLockMethod(ctx)));
        appendField(sb, String.valueOf(Prefs.unlockDuration(ctx)));
        appendField(sb, String.valueOf(Prefs.inactivityMinutes(ctx)));
        appendField(sb, Prefs.lockOnScreenOff(ctx) ? "1" : "0");
        appendField(sb, Prefs.protectionEnabled(ctx) ? "1" : "0");
        appendSet(sb, Prefs.protectedApps(ctx));
        appendSet(sb, Prefs.excludedApps(ctx));
        appendSet(sb, Prefs.appMethodOverrides(ctx));
        Profiles.Evaluation eval = Profiles.evaluate(ctx);
        appendField(sb, eval.trusted ? "1" : "0");
        appendSet(sb, eval.effectiveProtected);
        appendField(sb, PasswordManager.verifierFingerprint(ctx));
        appendField(sb, RecoveryManager.verifierFingerprint(ctx));
        return sb.toString();
    }

    private static void appendField(StringBuilder sb, String value) {
        if (value == null) value = "";
        sb.append(value.length()).append(':').append(value).append(';');
    }

    private static void appendSet(StringBuilder sb, Set<String> set) {
        if (set == null || set.isEmpty()) {
            appendField(sb, "0");
            return;
        }
        List<String> sorted = new ArrayList<>(set);
        Collections.sort(sorted);
        appendField(sb, String.valueOf(sorted.size()));
        for (String s : sorted) {
            appendField(sb, s);
        }
    }

    /**
     * Arm a new authentication request for {@code pkg} (the lock screen
     * is about to ask for fingerprint/face/password for this app) and
     * return its request id. Arming supersedes any earlier still-pending
     * request for the same package — only the newest lock screen can
     * complete an unlock. The request is bound to the CURRENT policy
     * revision, computed fresh: if any policy input changes while the
     * prompt is outstanding, {@link #unlock} refuses the completion
     * (v1.3.1, M01/M02).
     */
    public static long beginRequest(Context ctx, String pkg) {
        if (pkg == null) return NO_REQUEST;
        long id = REQUEST_SEQ.incrementAndGet();
        synchronized (LOCK) {
            // v1.3.2 (C01): the fresh revision is computed INSIDE the
            // lock, so the revision a request is armed under and the
            // arming itself are serialized against policy mutation and
            // session mutation — no change can slip between the check
            // and the write.
            Revision revision = policyRevision(ctx, true);
            PENDING.put(pkg, new PendingRequest(id, revision));
        }
        return id;
    }

    /** Cancel {@code pkg}'s pending request, if any (its lock screen went
     *  away without completing). A late callback for it is refused. */
    public static void cancelPending(String pkg) {
        if (pkg == null) return;
        synchronized (LOCK) {
            PENDING.remove(pkg);
        }
    }

    /**
     * Cancel EVERY pending request (protection paused — Dot Round 4:
     * pausing must invalidate outstanding authentication requests, so a
     * prompt that completes during the pause cannot bank an unlock that
     * outlives it). Completed per-app sessions are untouched: Pause is a
     * suspension of gating, not a lock event.
     */
    public static void cancelAllPending() {
        synchronized (LOCK) {
            PENDING.clear();
        }
    }

    /**
     * Unlock ONLY {@code pkg}, and only if the completion is still
     * valid: {@code gen} is the current generation, {@code requestId}
     * is the package's currently armed request, AND that request was
     * armed under the policy revision that is STILL in force (v1.3.1 —
     * a method/duration/profile/credential change landing mid-prompt
     * invalidates the prompt). Returns true if that package is now
     * unlocked. The request is consumed either way it succeeds, so it
     * can never be replayed.
     */
    public static boolean unlock(Context ctx, String pkg, int gen, long requestId) {
        if (pkg == null || requestId == NO_REQUEST) return false;
        boolean unlocked;
        synchronized (LOCK) {
            // v1.3.2 (C01): completion-critical evaluation bypasses
            // BOTH caches — the revision is computed fresh (fresh=true
            // skips the 750 ms revision cache, and Session always calls
            // Profiles.evaluate directly, never the watcher's ~2 s
            // evaluation cache) — and the whole validate-and-mutate
            // sequence runs inside the one session lock, serialized
            // against arming, locking, and policy reconciliation.
            Revision currentRevision = policyRevision(ctx, true);
            if (gen != GENERATION.get()) return false;
            PendingRequest armed = PENDING.get(pkg);
            if (armed == null || armed.id != requestId) return false;
            if (!armed.revision.equals(currentRevision)) return false;
            PENDING.remove(pkg);
            UNLOCKED.put(pkg, new UnlockRecord(
                    SystemClock.elapsedRealtime(), gen, currentRevision));
            unlocked = true;
        }
        if (unlocked) {
            for (Listener l : LISTENERS) {
                try {
                    l.onUnlock(pkg);
                } catch (Exception ignored) {
                }
            }
        }
        return unlocked;
    }

    /** Drop one package's session AND cancel its pending request (e.g.
     *  it was just removed from the protected list — its unlock, and any
     *  authentication still in flight for it, must die with the
     *  deselection). */
    public static void lockPackage(String pkg) {
        if (pkg == null) return;
        synchronized (LOCK) {
            UNLOCKED.remove(pkg);
            PENDING.remove(pkg);
        }
        for (Listener l : LISTENERS) {
            try {
                l.onLockPackage(pkg);
            } catch (Exception ignored) {
            }
        }
    }

    /** Lock EVERYTHING (screen off, protection toggled off, "Lock all
     *  now"): clears all per-app sessions and pending requests, and
     *  bumps the generation so in-flight auth callbacks from before the
     *  lock cannot resurrect any of them. */
    public static void lock() {
        synchronized (LOCK) {
            UNLOCKED.clear();
            PENDING.clear();
            GENERATION.incrementAndGet();
        }
        for (Listener l : LISTENERS) {
            try {
                l.onLockAll();
            } catch (Exception ignored) {
            }
        }
    }
}
