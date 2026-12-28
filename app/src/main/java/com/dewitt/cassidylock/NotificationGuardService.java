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
 *    are posted with tag = original package): when that package
 *    relocks, the sweep re-holds the returned copy instead of leaving
 *    it visible — without a loop, because our own posts are recognized
 *    by their returned-record, never re-intercepted as new posts.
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
     *  key. This is the original-package association that lets a
     *  relock manage a returned copy (C02). */
    private static final Map<String, String> RETURNED = new ConcurrentHashMap<>();
    /** Keys we cancelled ourselves — their onNotificationRemoved is the
     *  hold landing, not the user/app dismissing them. */
    private static final Set<String> SELF_CANCELLING = ConcurrentHashMap.newKeySet();

    private final Session.Listener sessionListener = new Session.Listener() {
        @Override
        public void onUnlock(String pkg) {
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
        Session.addListener(sessionListener);
        restorePersisted();
        sweep();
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
        // user, or cancelled by us during a re-hold): forget its
        // returned-record. Its key is a system key for our package, so
        // it can never collide with the HELD map's original keys.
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
    }

    private boolean shouldHold(String pkg) {
        if (Session.isUnlocked(this, pkg)) return false;
        return Profiles.isEffectivelyProtected(this, pkg);
    }

    /** Hold anything currently in the shade that belongs to a locked,
     *  protected app (used at connect and at every lock-all). Also
     *  re-holds OUR returned copies whose original package has relocked
     *  (v1.3.2, C02). */
    private void sweep() {
        if (!Prefs.hideNotifications(this)) return;
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active == null) return;
            for (StatusBarNotification sbn : active) {
                String pkg = sbn.getPackageName();
                if (pkg == null) continue;
                if (pkg.equals(getPackageName())) {
                    reholdReturned(sbn);
                    continue;
                }
                if (HELD.containsKey(sbn.getKey())) continue;
                if (isNeverHeld(sbn)) continue;
                if (shouldHold(pkg)) hold(sbn);
            }
        } catch (Exception ignored) {
        }
    }

    /** A returned copy (posted by us, tagged with its original
     *  package) whose app has relocked: hold it again under its
     *  ORIGINAL key, so the unlock-release cycle keeps working and
     *  the copy does not defeat the relock. Persist-before-cancel and
     *  the canReturn gate apply exactly as for a fresh hold. */
    private void reholdReturned(StatusBarNotification sbn) {
        String tag = sbn.getTag();
        if (tag == null) return;
        String origKey = RETURNED.get(returnedKey(tag, sbn.getId()));
        if (origKey == null) return; // not one of our returned copies
        if (!shouldHold(tag)) return; // its app is not locked right now
        if (!canReturn()) return;
        Notification n = sbn.getNotification();
        if (n == null) return;
        Bundle extras = n.extras;
        String title = extras != null ? String.valueOf(extras.getCharSequence(
                Notification.EXTRA_TITLE, "")) : "";
        String text = extras != null ? String.valueOf(extras.getCharSequence(
                Notification.EXTRA_TEXT, "")) : "";
        if (title.trim().isEmpty() && text.trim().isEmpty()) return;
        HELD.put(origKey, new Held(origKey, tag, n, title, text,
                sbn.getPostTime(), n.visibility));
        if (!persist()) {
            HELD.remove(origKey);
            return;
        }
        RETURNED.remove(returnedKey(tag, sbn.getId()));
        persist();
        SELF_CANCELLING.add(sbn.getKey());
        try {
            cancelNotification(sbn.getKey());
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
