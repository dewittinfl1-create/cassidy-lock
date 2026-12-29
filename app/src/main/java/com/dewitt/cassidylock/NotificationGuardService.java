package com.dewitt.cassidylock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import androidx.core.app.NotificationCompat;
import androidx.core.graphics.drawable.IconCompat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hide notifications for locked apps (v1.3.0) — the full hold-and-return
 * version Chris asked for, not the lock-screen-only halfway setting.
 *
 * How it works, honestly: Android gives a notification-listener app the
 * power to cancel another app's notifications from the shade. So while
 * a package is PROTECTED and LOCKED, this service cancels each of its
 * notifications the moment it posts and keeps a copy; the moment the
 * package is UNLOCKED (Session listener), the held notifications are
 * re-posted so nothing is lost. While the package is unlocked, its
 * notifications are never touched. When everything locks (screen off),
 * a sweep holds any of its notifications still sitting in the shade.
 *
 * Two platform truths, stated rather than hidden:
 *  - A re-posted notification is posted BY Cassidy Lock (with the
 *    original app's icon, title, text, and — while this process lives —
 *    its original tap action). Android reserves true cross-app
 *    re-posting to the system; every third-party locker that offers
 *    this feature does the same.
 *  - Held data survives a listener rebind (static map). If the whole
 *    process dies while holding notifications, the persisted metadata
 *    is re-posted on the next connect with the app's launch intent —
 *    title and text survive; a custom tap action may not.
 *
 * The feature needs BOTH the in-app toggle (Prefs.hideNotifications)
 * and Android's one-time "Notification access" grant for Cassidy Lock.
 * Without the grant this service simply never binds.
 *
 * v1.3.1 (Dot Round 7, M06 / PRIV-01) — what is NEVER held:
 *  - call, alarm, and system-category notifications, and anything
 *    flagged ongoing-event or foreground-service (alarms, calls in
 *    progress, navigation, media/session controls): these are never
 *    cancelled, whatever the lock state — a held alarm is a missed
 *    alarm, and Dot's rule is absolute: never intercept emergency,
 *    call, alarm, critical, or ongoing notifications.
 *  - notifications from essential system packages (the shared
 *    Profiles.isEssential set — now step 1 of isEffectivelyProtected,
 *    so a user-protected dialer can never have its call notifications
 *    held while the lock path itself never gates it).
 *  - notifications with no readable title AND no text: cancelling one
 *    would destroy it for a re-post that carries nothing — never cancel
 *    what cannot be meaningfully returned.
 * And a release-safety rule: if Cassidy Lock's own notifications are
 * disabled at release time (so a re-post cannot land), the held copies
 * are KEPT, not dropped — they release on a later unlock when posting
 * works again. Held copies are only ever discarded when the original
 * is dismissed/cancelled by its own app or the user.
 *
 * v1.3.2 (Dot Round 9, C02 / NOTIF-01) — retention & restoration
 * integrity. Android offers no atomic cancel+persist+repost
 * transaction across apps, so this feature remains explicitly
 * BEST-EFFORT; what changed is that every destructive step is now
 * gated on a viable return path:
 *  - Posting availability is checked at the CHANNEL level, not just
 *    areNotificationsEnabled(): if Cassidy Lock's notifications are
 *    off OR the "Returned notifications" channel is blocked, new
 *    originals are NOT cancelled (there would be no way back for
 *    them), and releases keep holding instead of dropping copies.
 *  - The held record is committed to durable storage (synchronous
 *    commit) BEFORE the original is cancelled; a persistence failure
 *    leaves the original completely untouched.
 *  - A failed re-post RETAINS the held record (release removes a
 *    record only after its re-post succeeds).
 *  - Returned copies keep their original-package association (they
 *    are posted with tag = original package). v1.3.2 re-held a
 *    returned copy when its package relocked; v1.3.7 REVERSES that —
 *    see the v1.3.7 note below. Our own posts are still never
 *    intercepted as new posts (skipped by package in
 *    onNotificationPosted).
 *  - A returned copy is never LESS private than the original: the
 *    original's lock-screen visibility is captured at hold time and
 *    restored at re-post (pre-v1.3.2 records default to PRIVATE).
 *  - Held metadata is BOUNDED: at most 50 items, at most 7 days old,
 *    pruned on every persist. The owner can inspect, return, or
 *    delete held items from Security → Notifications (behind the app
 *    gate) — the safe management path that also serves when the
 *    feature is switched off or notification access is revoked
 *    (revocation unbinds this listener, which stops interception by
 *    construction; the management path needs no listener).
 *
 * v1.3.6 — the private placeholder (Tier 1 of the §14 audit; Chris,
 * Dec 29, 2026: "is it possible that I can see I have a notification
 * from her but it's still private because it shows absolutely
 * nothing"). Hold-and-return above is unchanged; this layer only
 * makes a held notification's EXISTENCE visible in the shade. While
 * an app has anything held, Cassidy Lock posts ONE placeholder for
 * it on a silent channel: the app's label (from PackageManager) and
 * the held count — never a sender, title, text, excerpt, or any
 * other byte of an original notification; the placeholder code below
 * reads nothing from a Held record but its package name. The
 * placeholder is updated as the count changes and cancelled when the
 * app unlocks (its held copies return) or its held set empties;
 * tapping it routes to the per-app gate (LockActivity). It is gated
 * on the parent toggle, the "Show a private placeholder" sub-toggle
 * (Prefs.showNotificationPlaceholder, default ON — Chris's explicit
 * ask), and the notification-access grant; with any of those off,
 * behaviour is exactly v1.3.5's total silence.
 *
 * v1.3.7 — the bounce-loop fix (Chris's field report, Dec 29, 2026,
 * 09:03 ET). His sequence: a notification is held for a locked app →
 * placeholder + tone fire correctly (he had set the placeholder
 * channel to Alert with a sound) → he unlocks, opens the app, reads
 * the notification in the app, closes it → the phone notifies him
 * AGAIN with the tone, and a notification sits in the shade as if
 * unread; swiping the shade clear was his workaround. The loop was
 * the v1.3.2 re-hold: on relock, the sweep found our returned copy
 * in the shade and re-held it — re-posting the placeholder (now
 * audible on his channel setting) and presenting an already-read
 * item as new. And nothing ever retired the returned copy after he
 * had read the original in the app. Two rules now govern returned
 * copies:
 *  - A returned item is NEVER re-held, never re-posts a placeholder,
 *    and never re-alerts. The persisted RETURNED set (the returned
 *    key/id set) is the mark: every sweep path skips our own posts
 *    outright, and the re-hold method is gone — the skip is
 *    structural, not a check one path could forget. (This reverses
 *    the v1.3.2 C02 re-hold deliberately: a delivered copy that
 *    stays visible across a relock is the accepted cost; a copy
 *    that bounces back as a fresh alert is the defect Chris hit.)
 *  - When the protected app is actually opened under a live unlock
 *    session, its returned shade copies are cancelled
 *    ({@link #cancelReturnedCopies}): he is reading the originals in
 *    the app, so our re-posts are redundant from that moment. The
 *    watcher calls it when the foreground app is positively
 *    identified as unlocked, and the session listener calls it for
 *    copies returned by EARLIER releases the moment a new session
 *    begins. Returned copies for apps he never opens stay in the
 *    shade until he dismisses them — the nothing-lost property is
 *    preserved.
 */
public class NotificationGuardService extends NotificationListenerService {

    private static final String CHANNEL_ID = "returned_notifications";
    private static final String STORE = "held_notifications";
    private static final String KEY_HELD = "held";
    private static final String KEY_RETURNED = "returned";
    private static final String SEP = "\u0001";

    /** Bounded retention for held metadata (C02): count and age caps,
     *  enforced on every persist. */
    private static final int MAX_HELD_ITEMS = 50;
    private static final long MAX_HELD_AGE_MS = 7L * 24 * 60 * 60 * 1000;

    private static final class Held {
        final String key;
        final String pkg;
        final Notification notification; // may be null after a process restart
        final String title;
        final String text;
        final long postTime;
        /** The original's lock-screen visibility (Notification.VISIBILITY_*). */
        final int visibility;

        Held(String key, String pkg, Notification notification, String title, String text,
             long postTime, int visibility) {
            this.key = key;
            this.pkg = pkg;
            this.notification = notification;
            this.title = title;
            this.text = text;
            this.postTime = postTime;
            this.visibility = visibility;
        }
    }

    /** Static so a listener rebind keeps the held set (same process). */
    private static final Map<String, Held> HELD = new ConcurrentHashMap<>();
    /** Returned copies currently sitting in the shade, keyed by
     *  "originalPackage|notificationId" → the original notification's
     *  key. This is the original-package association (C02) — and,
     *  since v1.3.7, the permanent never-re-hold mark: presence in
     *  this PERSISTED set is what identifies a shade item as an
     *  already-delivered copy (sweeps skip our own posts outright),
     *  and it is what cancelReturnedCopies retires when the app is
     *  opened under a session. */
    private static final Map<String, String> RETURNED = new ConcurrentHashMap<>();
    /** Keys we cancelled ourselves — their onNotificationRemoved is the
     *  hold landing, not the user/app dismissing them. */
    private static final Set<String> SELF_CANCELLING = ConcurrentHashMap.newKeySet();

    // ---- v1.3.6: private placeholders (see the class doc) ----

    private static final String PLACEHOLDER_CHANNEL_ID = "held_placeholders";
    private static final String KEY_PLACEHOLDER_PKGS = "placeholder_pkgs";
    private static final String PLACEHOLDER_GROUP = "cassidy_lock_held_placeholders";
    /** One placeholder per package: posted with tag = package name and
     *  this fixed id, so an update or cancel always finds the same one. */
    private static final int PLACEHOLDER_ID = 0xC1A0;

    /** Packages with a placeholder currently posted. Persisted in the
     *  held store (KEY_PLACEHOLDER_PKGS) so a process death can still
     *  reconcile — cancel or refresh — placeholders it left up. */
    private static final Set<String> PLACEHOLDER_PKGS = ConcurrentHashMap.newKeySet();
    private static boolean placeholderPkgsLoaded = false;

    private final Session.Listener sessionListener = new Session.Listener() {
        @Override
        public void onUnlock(String pkg) {
            // v1.3.7: a session beginning for this package retires any
            // returned copies from EARLIER returns still sitting in
            // the shade (e.g. posted by the owner's "Return all" in
            // Security) — he is about to read the originals in the
            // app itself. The copies THIS unlock is about to return
            // are posted by releasePackage below and retired by the
            // watcher's foreground path as the app comes forward.
            cancelReturnedCopies(NotificationGuardService.this, pkg);
            releasePackage(pkg);
        }

        @Override
        public void onLockPackage(String pkg) {
            // Deselected / excluded: no longer protected, so anything
            // held for it goes back — holding it would just lose it.
            releasePackage(pkg);
        }

        @Override
        public void onLockAll() {
            sweep();
        }
    };

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        createChannel();
        createPlaceholderChannel();
        Session.addListener(sessionListener);
        restorePersisted();
        sweep();
        // v1.3.6: reconcile placeholders left by a previous process
        // (or raised while this listener was unbound) with the held
        // state as it now stands.
        syncAllPlaceholders(this);
    }

    @Override
    public void onListenerDisconnected() {
        Session.removeListener(sessionListener);
        super.onListenerDisconnected();
    }

    /** Categories/flags that are never held, whatever the lock state
     *  (v1.3.1, M06): calls, alarms, system notifications, ongoing
     *  events and foreground-service notifications. */
    private boolean isNeverHeld(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        if (n == null) return true;
        String category = n.category;
        if (Notification.CATEGORY_CALL.equals(category)
                || Notification.CATEGORY_ALARM.equals(category)
                || Notification.CATEGORY_SYSTEM.equals(category)) {
            return true;
        }
        return (n.flags & (Notification.FLAG_ONGOING_EVENT
                | Notification.FLAG_FOREGROUND_SERVICE)) != 0;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals(getPackageName())) return;
        if (!Prefs.hideNotifications(this)) return;
        if (isNeverHeld(sbn)) return;
        if (!shouldHold(pkg)) return;
        hold(sbn);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        if (SELF_CANCELLING.remove(sbn.getKey())) {
            return; // our own hold-cancel — the held copy stays
        }
        // One of OUR returned copies was removed (dismissed by the
        // user, or cancelled by cancelReturnedCopies when its app was
        // opened — v1.3.7; that path removes the record itself first,
        // so this is then a no-op): forget its returned-record. Its
        // key is a system key for our package, so it can never
        // collide with the HELD map's original keys.
        if (sbn.getPackageName() != null && sbn.getPackageName().equals(getPackageName())
                && sbn.getTag() != null) {
            if (RETURNED.remove(returnedKey(sbn.getTag(), sbn.getId())) != null) {
                persist();
            }
            return;
        }
        // The original is gone for another reason (the app cancelled it,
        // or the user dismissed it): drop our held copy so it can't
        // resurrect later.
        if (HELD.remove(sbn.getKey()) != null) {
            persist();
            // v1.3.6: the held count for this package just dropped —
            // update (or, at zero, cancel) its placeholder.
            syncPlaceholder(this, sbn.getPackageName());
        }
    }

    private static String returnedKey(String pkg, int id) {
        return pkg + "|" + id;
    }

    /**
     * Hold = durably persist the copy FIRST, then cancel the original
     * from the shade (v1.3.2, C02). If Cassidy Lock cannot currently
     * return notifications (its notifications are off or the return
     * channel is blocked), the original is not touched at all — never
     * destructively intercept without a viable way back (NOTIF-01).
     * If the persist fails, the original is likewise left untouched.
     */
    private void hold(StatusBarNotification sbn) {
        if (!canReturn()) return;
        Notification n = sbn.getNotification();
        Bundle extras = n.extras;
        String title = extras != null ? String.valueOf(extras.getCharSequence(
                Notification.EXTRA_TITLE, "")) : "";
        String text = extras != null ? String.valueOf(extras.getCharSequence(
                Notification.EXTRA_TEXT, "")) : "";
        // v1.3.1 (M06): never cancel what cannot be meaningfully
        // returned — a notification with no readable title and no text
        // would be destroyed by holding it.
        if (title.trim().isEmpty() && text.trim().isEmpty()) return;
        HELD.put(sbn.getKey(), new Held(sbn.getKey(), sbn.getPackageName(), n,
                title, text, sbn.getPostTime(), n.visibility));
        if (!persist()) {
            // Not durably retained → do NOT cancel the original.
            HELD.remove(sbn.getKey());
            return;
        }
        SELF_CANCELLING.add(sbn.getKey());
        try {
            cancelNotification(sbn.getKey());
        } catch (Exception ignored) {
        }
        // v1.3.6: something is now held for this package — raise or
        // refresh its private placeholder.
        syncPlaceholder(this, sbn.getPackageName());
    }

    private boolean shouldHold(String pkg) {
        if (Session.isUnlocked(this, pkg)) return false;
        return Profiles.isEffectivelyProtected(this, pkg);
    }

    /** Hold anything currently in the shade that belongs to a locked,
     *  protected app (used at connect and at every lock-all — which is
     *  also every relock, since screen-off / lock-all-now / protection
     *  changes all funnel through Session.lock() → onLockAll).
     *  v1.3.7: OUR OWN posts found in the shade — returned copies and
     *  placeholders — are skipped outright. A returned copy is never
     *  re-held (the v1.3.2 re-hold was the bounce loop of Chris's
     *  Dec 29 report: relock → re-hold → placeholder re-post → tone
     *  again for an already-read item); it stays where it is until
     *  the app is opened under a session (cancelReturnedCopies) or
     *  the owner dismisses it. Placeholders are managed solely by
     *  the placeholder sync. */
    private void sweep() {
        if (!Prefs.hideNotifications(this)) return;
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active == null) return;
            for (StatusBarNotification sbn : active) {
                String pkg = sbn.getPackageName();
                if (pkg == null) continue;
                if (pkg.equals(getPackageName())) continue; // v1.3.7: never re-hold our own
                if (HELD.containsKey(sbn.getKey())) continue;
                if (isNeverHeld(sbn)) continue;
                if (shouldHold(pkg)) hold(sbn);
            }
        } catch (Exception ignored) {
        }
    }

    /** Re-post everything held for one package (it just unlocked, or
     *  stopped being protected). A record is removed ONLY after its
     *  re-post succeeds (v1.3.2, C02): a failed return keeps the held
     *  copy for a later attempt instead of silently losing it. */
    private void releasePackage(String pkg) {
        if (!canReturn()) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        boolean changed = false;
        for (Held held : new ArrayList<>(HELD.values())) {
            if (!held.pkg.equals(pkg)) continue;
            if (repost(this, nm, held)) {
                HELD.remove(held.key);
                RETURNED.put(returnedKey(held.pkg, held.key.hashCode()), held.key);
                changed = true;
            }
        }
        if (changed) persist();
        // v1.3.6: whatever is still held for this package (zero, after
        // a full release) is what its placeholder must now say.
        syncPlaceholder(this, pkg);
    }

    /**
     * v1.3.7: retire one package's RETURNED shade copies — the app has
     * been opened under a live unlock session, so the owner is reading
     * the originals in the app and our re-posts are redundant. Called
     * by the watcher when the foreground app is positively identified
     * as unlocked (250 ms poll — this is a cheap no-op when the
     * package has no returned records), and by the session listener
     * when a session begins (for copies returned by earlier releases).
     * Copies for packages that are never opened are NOT touched here:
     * they stay in the shade until dismissed (nothing-lost).
     *
     * A returned copy was posted by us with tag = the original
     * package and id = the original key's hash, and its RETURNED
     * record key is "originalPackage|id". Cancelling removes the
     * record first, then the shade copy; the listener's
     * onNotificationRemoved for our own cancel finds the record
     * already gone and does nothing. The placeholder id is skipped
     * defensively — a placeholder is not a returned copy, whatever a
     * hash collision might claim.
     */
    public static void cancelReturnedCopies(Context ctx, String pkg) {
        if (pkg == null) return;
        loadPersistedReturned(ctx);
        List<String> keys = new ArrayList<>();
        for (String k : RETURNED.keySet()) {
            int sep = k.lastIndexOf('|');
            if (sep > 0 && k.substring(0, sep).equals(pkg)) {
                keys.add(k);
            }
        }
        if (keys.isEmpty()) return;
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
        boolean changed = false;
        for (String k : keys) {
            int id;
            try {
                id = Integer.parseInt(k.substring(k.lastIndexOf('|') + 1));
            } catch (NumberFormatException e) {
                continue;
            }
            if (id == PLACEHOLDER_ID) continue;
            if (RETURNED.remove(k) != null) {
                changed = true;
                if (nm != null) {
                    try {
                        nm.cancel(pkg, id);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        if (changed) persistState(ctx);
    }

    /** Post one held notification back, under our identity with the
     *  original package as the tag. Returns false when the post could
     *  not be made (caller retains the record). The copy is never less
     *  private than the original (C02): the original's own visibility
     *  is restored, not a blanket default. */
    private static boolean repost(Context ctx, NotificationManager nm, Held held) {
        try {
            NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL_ID)
                    .setContentTitle(held.title)
                    .setContentText(held.text)
                    .setWhen(held.postTime)
                    .setShowWhen(true)
                    .setAutoCancel(true)
                    .setVisibility(held.visibility)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE);
            IconCompat icon = appIcon(ctx, held.pkg);
            if (icon != null) {
                b.setSmallIcon(icon);
            } else {
                b.setSmallIcon(android.R.drawable.ic_dialog_email);
            }
            PendingIntent intent = null;
            if (held.notification != null) {
                intent = held.notification.contentIntent;
            }
            if (intent == null) {
                Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(held.pkg);
                if (launch != null) {
                    intent = PendingIntent.getActivity(ctx, held.key.hashCode(), launch,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                }
            }
            if (intent != null) b.setContentIntent(intent);
            nm.notify(held.pkg, held.key.hashCode(), b.build());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static IconCompat appIcon(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            Drawable d = pm.getApplicationIcon(pkg);
            Bitmap bitmap = Bitmap.createBitmap(
                    Math.max(1, d.getIntrinsicWidth()), Math.max(1, d.getIntrinsicHeight()),
                    Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            d.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
            d.draw(canvas);
            return IconCompat.createWithBitmap(bitmap);
        } catch (Exception e) {
            return null;
        }
    }

    // ---- posting availability (C02) ----

    private boolean canReturn() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return canReturn(this, nm);
    }

    /**
     * True only if a notification we post right now can actually land:
     * the app-level switch AND the return channel must both be open.
     * areNotificationsEnabled() alone is NOT sufficient (Dot Round 9):
     * the user can block the one channel while the app stays enabled.
     * A missing channel is created and re-read — a channel the user
     * deleted or blocked resurrects with the user's settings, so the
     * re-read is the truth.
     */
    private static boolean canReturn(Context ctx, NotificationManager nm) {
        if (nm == null) return false;
        if (!nm.areNotificationsEnabled()) return false;
        NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
        if (ch == null) {
            createChannel(ctx, nm);
            ch = nm.getNotificationChannel(CHANNEL_ID);
            if (ch == null) return true; // no block determinable; posting will tell
        }
        return ch.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    // ---- persistence of held metadata across a process death ----

    private static SharedPreferences store(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    /**
     * Persist the held + returned state with a SYNCHRONOUS commit and
     * report success (v1.3.2, C02): the destructive steps (cancelling
     * an original, dropping a returned-record) are gated on this
     * returning true. Retention bounds are enforced here, on every
     * write: entries older than 7 days are dropped, and at most the
     * 50 newest are kept.
     */
    private boolean persist() {
        return persistState(getApplicationContext());
    }

    private static boolean persistState(Context ctx) {
        pruneHeld();
        Set<String> rows = new HashSet<>();
        for (Held h : HELD.values()) {
            rows.add(h.key + SEP + h.pkg + SEP + h.postTime + SEP
                    + h.title.replace('\u0001', ' ') + SEP
                    + h.text.replace('\u0001', ' ') + SEP + h.visibility);
        }
        Set<String> returnedRows = new HashSet<>();
        for (Map.Entry<String, String> e : RETURNED.entrySet()) {
            returnedRows.add(e.getKey() + SEP + e.getValue());
        }
        return store(ctx).edit()
                .putStringSet(KEY_HELD, rows)
                .putStringSet(KEY_RETURNED, returnedRows)
                .commit();
    }

    private static void pruneHeld() {
        long cutoff = System.currentTimeMillis() - MAX_HELD_AGE_MS;
        List<Held> all = new ArrayList<>(HELD.values());
        for (Held h : all) {
            if (h.postTime < cutoff) HELD.remove(h.key);
        }
        if (HELD.size() > MAX_HELD_ITEMS) {
            all = new ArrayList<>(HELD.values());
            all.sort((a, b) -> Long.compare(a.postTime, b.postTime));
            for (int i = 0; i < all.size() - MAX_HELD_ITEMS; i++) {
                HELD.remove(all.get(i).key);
            }
        }
    }

    /** Parse the persisted held rows (used when the in-memory map is
     *  empty — a previous process died, or the listener never ran). */
    private static List<Held> loadPersistedHeld(Context ctx) {
        List<Held> out = new ArrayList<>();
        Set<String> rows = store(ctx).getStringSet(KEY_HELD, null);
        if (rows == null) return out;
        for (String row : rows) {
            String[] parts = row.split(SEP, -1);
            if (parts.length < 5) continue;
            long postTime;
            try {
                postTime = Long.parseLong(parts[2]);
            } catch (NumberFormatException e) {
                postTime = System.currentTimeMillis();
            }
            int visibility = Notification.VISIBILITY_PRIVATE;
            if (parts.length >= 6) {
                try {
                    visibility = Integer.parseInt(parts[5]);
                } catch (NumberFormatException ignored) {
                }
            }
            out.add(new Held(parts[0], parts[1], null, parts[3], parts[4],
                    postTime, visibility));
        }
        return out;
    }

    private static void loadPersistedReturned(Context ctx) {
        if (!RETURNED.isEmpty()) return;
        Set<String> rows = store(ctx).getStringSet(KEY_RETURNED, null);
        if (rows == null) return;
        for (String row : rows) {
            String[] parts = row.split(SEP, -1);
            if (parts.length >= 2) RETURNED.put(parts[0], parts[1]);
        }
    }

    /** The held set as other components should see it: the live map
     *  when the listener has run in this process, else the persisted
     *  rows. */
    private static List<Held> heldView(Context ctx) {
        if (!HELD.isEmpty()) return new ArrayList<>(HELD.values());
        return loadPersistedHeld(ctx);
    }

    /** On connect, if the in-memory map is empty but a previous process
     *  died holding notifications, re-post their persisted metadata —
     *  but only for packages that are no longer locked-and-protected
     *  (if they still are, keep holding: put them back in the map). */
    private void restorePersisted() {
        loadPersistedReturned(this);
        if (!HELD.isEmpty()) return;
        for (Held held : loadPersistedHeld(this)) {
            if (shouldHold(held.pkg) || !canReturn()) {
                // Still locked-and-protected — keep holding. Or: free
                // to return but posting is impossible right now (M06 /
                // C02) — keep holding rather than dropping it.
                HELD.put(held.key, held);
            } else {
                NotificationManager nm =
                        (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null && repost(this, nm, held)) {
                    RETURNED.put(returnedKey(held.pkg, held.key.hashCode()), held.key);
                } else {
                    HELD.put(held.key, held); // post failed — retain the record
                }
            }
        }
        persist();
        // v1.3.6: placeholders follow the restored held state.
        syncAllPlaceholders(this);
    }

    // ---- v1.3.6: private placeholders ----
    // Everything in this section reads from a Held record ONLY its
    // package name (to count per package), and from PackageManager the
    // app's label. Held titles and texts are never touched here — that
    // restraint is the entire feature (see the class doc).

    private void createPlaceholderChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) createPlaceholderChannel(this, nm);
    }

    /** A dedicated LOW-importance channel: placeholders never make a
     *  sound or vibrate — they are there to be seen, not heard. */
    private static void createPlaceholderChannel(Context ctx, NotificationManager nm) {
        NotificationChannel channel = new NotificationChannel(
                PLACEHOLDER_CHANNEL_ID, "Held notification placeholders",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("One private marker per locked app that has "
                + "notifications held — the app's name and the held count "
                + "only, never any content.");
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    /** Notification access, read exactly the way SecurityActivity reads
     *  it: our package present in the system's enabled-listeners list.
     *  The app can only ever READ this — the grant itself is the
     *  owner's one-time choice on the system screen (§14). */
    private static boolean notificationAccessGranted(Context ctx) {
        String flat = Settings.Secure.getString(ctx.getContentResolver(),
                "enabled_notification_listeners");
        return flat != null && flat.contains(ctx.getPackageName());
    }

    /** Placeholders exist only while the whole feature is live: the
     *  parent toggle AND the placeholder sub-toggle AND the grant. Any
     *  one off and the shade keeps v1.3.5's total silence. */
    private static boolean placeholdersActive(Context ctx) {
        return Prefs.hideNotifications(ctx)
                && Prefs.showNotificationPlaceholder(ctx)
                && notificationAccessGranted(ctx);
    }

    private static int heldCountFor(Context ctx, String pkg) {
        int n = 0;
        for (Held h : heldView(ctx)) {
            if (h.pkg.equals(pkg)) n++;
        }
        return n;
    }

    private static void loadPlaceholderPkgs(Context ctx) {
        if (placeholderPkgsLoaded) return;
        placeholderPkgsLoaded = true;
        Set<String> rows = store(ctx).getStringSet(KEY_PLACEHOLDER_PKGS, null);
        if (rows != null) PLACEHOLDER_PKGS.addAll(rows);
    }

    private static void persistPlaceholderPkgs(Context ctx) {
        store(ctx).edit()
                .putStringSet(KEY_PLACEHOLDER_PKGS, new HashSet<>(PLACEHOLDER_PKGS))
                .apply();
    }

    /**
     * Bring one package's placeholder in line with its held count:
     * post or update it while the app has held notifications and the
     * feature is live; cancel it otherwise (app unlocked and emptied,
     * held copies returned, deleted or expired, or a toggle went off).
     * The posted content is the app's label and the held count —
     * nothing else exists in this notification.
     */
    public static void syncPlaceholder(Context ctx, String pkg) {
        if (pkg == null) return;
        loadPlaceholderPkgs(ctx);
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        int count = heldCountFor(ctx, pkg);
        if (count <= 0 || !placeholdersActive(ctx)) {
            if (PLACEHOLDER_PKGS.remove(pkg)) persistPlaceholderPkgs(ctx);
            nm.cancel(pkg, PLACEHOLDER_ID);
            return;
        }
        createPlaceholderChannel(ctx, nm);
        String label = pkg;
        try {
            PackageManager pm = ctx.getPackageManager();
            label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception ignored) {
        }
        // Tap → the existing per-app gate, on the watcher's own launch
        // route (LockActivity + EXTRA_PACKAGE, §14 Tier 1).
        Intent gate = new Intent(ctx, LockActivity.class);
        gate.putExtra(LockActivity.EXTRA_PACKAGE, pkg);
        gate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent tap = PendingIntent.getActivity(ctx, pkg.hashCode(), gate,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder b =
                new NotificationCompat.Builder(ctx, PLACEHOLDER_CHANNEL_ID)
                        .setContentTitle(label)
                        .setContentText(count + " held — content hidden while locked")
                        .setNumber(count)
                        .setGroup(PLACEHOLDER_GROUP)
                        .setContentIntent(tap)
                        .setAutoCancel(false)
                        .setOnlyAlertOnce(true)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
        IconCompat icon = appIcon(ctx, pkg);
        if (icon != null) {
            b.setSmallIcon(icon);
        } else {
            b.setSmallIcon(android.R.drawable.ic_lock_idle_lock);
        }
        nm.notify(pkg, PLACEHOLDER_ID, b.build());
        if (PLACEHOLDER_PKGS.add(pkg)) persistPlaceholderPkgs(ctx);
    }

    /** Reconcile every placeholder with the current held state — the
     *  packages one is remembered for, plus every package that
     *  currently has anything held. Used on listener connect, after
     *  the owner's bulk return/delete, and when a Settings toggle
     *  flips. */
    public static void syncAllPlaceholders(Context ctx) {
        loadPlaceholderPkgs(ctx);
        Set<String> pkgs = new HashSet<>(PLACEHOLDER_PKGS);
        for (Held h : heldView(ctx)) pkgs.add(h.pkg);
        for (String pkg : pkgs) syncPlaceholder(ctx, pkg);
    }

    // ---- owner management path (C02): inspect / return / delete ----
    // These run from SecurityActivity, which sits behind the app gate
    // (AUTH-03). They need no notification-listener binding: returning
    // posts OUR OWN notifications, and deleting only touches our own
    // store. That is what makes them the safe path when the feature is
    // off or access has been revoked.

    /** How many notifications are currently held. */
    public static int heldCount(Context ctx) {
        return heldView(ctx).size();
    }

    /** One human-readable line per held notification, newest first. */
    public static List<String> heldSummaries(Context ctx) {
        List<Held> items = heldView(ctx);
        items.sort((a, b) -> Long.compare(b.postTime, a.postTime));
        List<String> out = new ArrayList<>();
        PackageManager pm = ctx.getPackageManager();
        for (Held h : items) {
            String label = h.pkg;
            try {
                label = pm.getApplicationLabel(
                        pm.getApplicationInfo(h.pkg, 0)).toString();
            } catch (Exception ignored) {
            }
            String body = !h.title.isEmpty() ? h.title : h.text;
            if (body.length() > 60) body = body.substring(0, 60) + "…";
            out.add(label + " — " + body);
        }
        return out;
    }

    /**
     * Return EVERY held notification now, regardless of lock state —
     * the owner's explicit release from the Security screen. Returns
     * false (keeping every record) when posting is currently
     * impossible or any single re-post fails.
     */
    public static boolean releaseAllHeld(Context ctx) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
        if (!canReturn(ctx, nm)) return false;
        boolean seededFromStore = HELD.isEmpty();
        List<Held> items = heldView(ctx);
        if (seededFromStore) {
            for (Held h : items) HELD.put(h.key, h);
        }
        boolean allReturned = true;
        for (Held h : items) {
            if (repost(ctx, nm, h)) {
                HELD.remove(h.key);
                RETURNED.put(returnedKey(h.pkg, h.key.hashCode()), h.key);
            } else {
                allReturned = false;
            }
        }
        persistState(ctx);
        // v1.3.6: held counts just changed wholesale — reconcile every
        // placeholder (a package whose return failed keeps its count,
        // and its placeholder).
        syncAllPlaceholders(ctx);
        return allReturned;
    }

    /** Delete every held copy and forget every returned-record. The
     *  originals were already cancelled from the shade when held;
     *  deleting drops our copies for good (the Security screen says
     *  exactly this before confirming). */
    public static void deleteAllHeld(Context ctx) {
        HELD.clear();
        RETURNED.clear();
        persistState(ctx);
        // v1.3.6: nothing is held any more — every placeholder goes.
        syncAllPlaceholders(ctx);
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) createChannel(this, nm);
    }

    private static void createChannel(Context ctx, NotificationManager nm) {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Returned notifications",
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription(
                "Notifications that were held while an app was locked, returned on unlock.");
        nm.createNotificationChannel(channel);
    }
}
