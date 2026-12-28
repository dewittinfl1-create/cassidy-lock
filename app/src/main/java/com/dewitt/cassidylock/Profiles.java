package com.dewitt.cassidylock;

import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Lock profiles (v1.3.0): named, scheduled sets of protected apps with
 * optional place conditions (trusted Wi-Fi networks / trusted Bluetooth
 * devices).
 *
 * Semantics — deliberately simple, and stated the same way in the UI:
 *  - A profile is ACTIVE when it is enabled, today's weekday is in its
 *    day set, the current time is inside its window (windows may run
 *    past midnight), AND every place condition it declares is met (a
 *    declared Wi-Fi set requires being connected to one of those
 *    networks; a declared Bluetooth set requires one of those devices
 *    to be connected).
 *  - While at least one LOCK profile (non-empty app set) is active, the
 *    union of the active lock profiles' app sets REPLACES the main
 *    protected list. When none is active, the main list applies.
 *  - A profile with an EMPTY app set is a TRUST profile: while it is
 *    active, nothing is locked at all (an auto-unlock context — e.g.
 *    "at home, on my Wi-Fi, in the evening"). A trust profile wins over
 *    lock profiles when both are active.
 *  - The user's trigger exclusions always win on top of everything.
 *
 * Storage: one JSON array in a private SharedPreferences store. The
 * engine re-evaluates on demand; the watcher caches an evaluation for a
 * couple of seconds so the Wi-Fi/Bluetooth queries don't run at poll
 * rate.
 */
public final class Profiles {

    private static final String STORE = "profiles";
    private static final String KEY_JSON = "profiles_json";

    public static final class Profile {
        public long id;
        public String name = "";
        public boolean enabled = true;
        /** Bit 0 = Monday … bit 6 = Sunday. */
        public int daysMask = 0x7F;
        /** Minutes of day, 0–1439. Window is [startMin, endMin); if
         *  endMin <= startMin the window wraps past midnight. */
        public int startMin = 0;
        public int endMin = 0;
        public Set<String> ssids = new HashSet<>();
        public Set<String> btAddrs = new HashSet<>();
        public Set<String> pkgs = new HashSet<>();

        public boolean isTrust() {
            return pkgs.isEmpty();
        }
    }

    public static final class Evaluation {
        /** Packages that should be gated right now (exclusions NOT applied). */
        public final Set<String> effectiveProtected;
        /** True when an active trust profile says "lock nothing" (and no
         *  Lock-all-now override is suppressing it — see below). */
        public final boolean trusted;
        /** Names of the profiles that are active, for status display. */
        public final List<String> activeNames;
        /** Identity of the currently active trust context (trust profile
         *  names + SSID + connected Bluetooth set), or null when no trust
         *  profile is active. Recorded BEFORE any Lock-all-now override
         *  is applied, so the override can be scoped to exactly this
         *  context (v1.3.1). */
        public final String trustKey;

        Evaluation(Set<String> effectiveProtected, boolean trusted,
                   List<String> activeNames, String trustKey) {
            this.effectiveProtected = effectiveProtected;
            this.trusted = trusted;
            this.activeNames = activeNames;
            this.trustKey = trustKey;
        }
    }

    // ---- Lock-all-now trust override (v1.3.1, Dot Round 7 §3) ----
    //
    // Dot's named dangerous combination: the owner taps "Lock all now"
    // while a trust profile is active and everything stays accessible —
    // the button appears to work while nothing locks. Rule: an explicit
    // Lock-all-now TEMPORARILY OVERRIDES trust for the trust context
    // that is active at that moment. Documented expiry: the override
    // ends after 15 minutes (monotonic), or the moment that trusted
    // context is LEFT or changes (different network/devices/profiles)
    // — and leaving CANCELS it permanently (v1.3.2, C01): returning to
    // the same context inside the window does NOT revive it — or on
    // reboot (the state is in-memory only) — whichever comes first.
    // While the override is in force, evaluation falls through to the
    // lock profiles / main list exactly as if no trust profile matched.

    /** How long a Lock-all-now press overrides an active trust context. */
    public static final long TRUST_OVERRIDE_MS = 15 * 60_000L;
    private static volatile String trustOverrideKey = null;
    private static volatile long trustOverrideUntilElapsed = 0;

    /** Record a Lock-all-now press: if a trust context is active right
     *  now, suppress it for {@link #TRUST_OVERRIDE_MS} (see above). */
    public static void noteLockAllNow(Context ctx) {
        Evaluation e = evaluate(ctx);
        if (e.trustKey != null) {
            trustOverrideKey = e.trustKey;
            trustOverrideUntilElapsed = SystemClock.elapsedRealtime() + TRUST_OVERRIDE_MS;
        }
    }

    /** True while a Lock-all-now override is in force for exactly this
     *  trust context. A different context (or an expired window) clears
     *  the override as a side effect — it was scoped to that context. */
    private static boolean isTrustOverrideInForce(String trustKey) {
        if (trustKey == null || trustOverrideKey == null) return false;
        if (!trustOverrideKey.equals(trustKey)
                || SystemClock.elapsedRealtime() >= trustOverrideUntilElapsed) {
            trustOverrideKey = null;
            trustOverrideUntilElapsed = 0;
            return false;
        }
        return true;
    }

    private static String buildTrustKey(List<String> trustNames, String ssid,
                                        Set<String> btConnected) {
        List<String> names = new ArrayList<>(trustNames);
        Collections.sort(names);
        List<String> bt = btConnected == null
                ? new ArrayList<>() : new ArrayList<>(btConnected);
        Collections.sort(bt);
        return "trust:" + names + "|ssid:" + (ssid == null ? "" : ssid) + "|bt:" + bt;
    }

    private Profiles() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    // ---- storage ----

    public static List<Profile> list(Context ctx) {
        List<Profile> out = new ArrayList<>();
        String json = prefs(ctx).getString(KEY_JSON, null);
        if (json == null) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Profile p = new Profile();
                p.id = o.optLong("id", 0);
                p.name = o.optString("name", "");
                p.enabled = o.optBoolean("enabled", true);
                p.daysMask = o.optInt("days", 0x7F);
                p.startMin = o.optInt("start", 0);
                p.endMin = o.optInt("end", 0);
                p.ssids = toSet(o.optJSONArray("ssids"));
                p.btAddrs = toSet(o.optJSONArray("bt"));
                p.pkgs = toSet(o.optJSONArray("pkgs"));
                out.add(p);
            }
        } catch (Exception ignored) {
            // Corrupt profile storage must never break locking: fall back
            // to "no profiles", which evaluates to the main list.
        }
        return out;
    }

    public static void save(Context ctx, List<Profile> profiles) {
        try {
            prefs(ctx).edit().putString(KEY_JSON, toJson(profiles)).apply();
        } catch (Exception ignored) {
        }
        // v1.3.2 (C01): profiles are a policy input (they drive the
        // evaluation inside the policy fingerprint) — a save is a
        // policy mutation and advances the epoch immediately.
        Session.notePolicyMutation(ctx);
    }

    /** Synchronous variant for BackupManager's restore transaction
     *  (v1.3.2, C03 / DATA-02): one commit, truthful result. Does NOT
     *  fire the policy-mutation hook itself — the restore calls
     *  Session.notePolicyMutation once for the whole transaction. */
    public static boolean saveSync(Context ctx, List<Profile> profiles) {
        try {
            return prefs(ctx).edit().putString(KEY_JSON, toJson(profiles)).commit();
        } catch (Exception e) {
            return false;
        }
    }

    private static String toJson(List<Profile> profiles) throws Exception {
        JSONArray arr = new JSONArray();
        for (Profile p : profiles) {
            JSONObject o = new JSONObject();
            o.put("id", p.id);
            o.put("name", p.name);
            o.put("enabled", p.enabled);
            o.put("days", p.daysMask);
            o.put("start", p.startMin);
            o.put("end", p.endMin);
            o.put("ssids", toArray(p.ssids));
            o.put("bt", toArray(p.btAddrs));
            o.put("pkgs", toArray(p.pkgs));
            arr.put(o);
        }
        return arr.toString();
    }

    private static Set<String> toSet(JSONArray arr) {
        Set<String> out = new HashSet<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String v = arr.optString(i, "");
                if (!v.isEmpty()) out.add(v);
            }
        }
        return out;
    }

    private static JSONArray toArray(Set<String> set) {
        JSONArray arr = new JSONArray();
        for (String v : set) arr.put(v);
        return arr;
    }

    // ---- evaluation engine ----

    public static Evaluation evaluate(Context ctx) {
        List<Profile> profiles = list(ctx);
        List<String> activeNames = new ArrayList<>();
        if (profiles.isEmpty()) {
            return new Evaluation(Prefs.protectedApps(ctx), false, activeNames, null);
        }
        Calendar now = Calendar.getInstance();
        // Calendar: Sunday=1 … Saturday=7 → our bit: Monday=0 … Sunday=6.
        int dow = now.get(Calendar.DAY_OF_WEEK);
        int dayBit = 1 << ((dow + 5) % 7);
        int minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);

        String ssid = null;
        boolean ssidRead = false;
        Set<String> btConnected = null;

        boolean anyLockActive = false;
        boolean trusted = false;
        List<String> trustNames = new ArrayList<>();
        Set<String> union = new HashSet<>();

        for (Profile p : profiles) {
            if (!p.enabled) continue;
            if ((p.daysMask & dayBit) == 0) continue;
            if (!inWindow(minute, p.startMin, p.endMin)) continue;
            if (!p.ssids.isEmpty()) {
                if (!ssidRead) {
                    ssid = currentSsid(ctx);
                    ssidRead = true;
                }
                if (ssid == null || !p.ssids.contains(ssid)) continue;
            }
            if (!p.btAddrs.isEmpty()) {
                if (btConnected == null) btConnected = connectedBluetooth(ctx);
                boolean hit = false;
                for (String addr : p.btAddrs) {
                    if (btConnected.contains(addr)) { hit = true; break; }
                }
                if (!hit) continue;
            }
            activeNames.add(p.name);
            if (p.isTrust()) {
                trusted = true;
                trustNames.add(p.name);
            } else {
                anyLockActive = true;
                union.addAll(p.pkgs);
            }
        }

        String trustKey = null;
        if (trusted) {
            trustKey = buildTrustKey(trustNames, ssid, btConnected);
        }
        // v1.3.2 (Dot Round 9, C01 qualification): leaving the trusted
        // context PERMANENTLY CANCELS its Lock-all-now override. This
        // check runs on EVERY evaluation — including evaluations where
        // no trust profile is active at all (trustKey == null) — so
        // the override cannot merely sleep while the context is gone
        // and revive if the user returns to the same context inside
        // the 15-minute window, which is what the v1.3.1 key-match
        // alone allowed.
        if (trustOverrideKey != null && !trustOverrideKey.equals(trustKey)) {
            trustOverrideKey = null;
            trustOverrideUntilElapsed = 0;
        }
        if (trusted && isTrustOverrideInForce(trustKey)) {
            // v1.3.1: a Lock-all-now press temporarily overrides trust
            // for exactly this context (documented expiry: 15 minutes
            // monotonic, or until the context is left — permanently,
            // per above — or reboot).
            trusted = false;
        }

        if (trusted) {
            return new Evaluation(new HashSet<>(), true, activeNames, trustKey);
        }
        if (anyLockActive) {
            return new Evaluation(union, false, activeNames, trustKey);
        }
        return new Evaluation(Prefs.protectedApps(ctx), false, activeNames, trustKey);
    }

    // ---- essential system exclusions (Dot Round 7 precedence, step 1) ----

    private static volatile String cachedLauncherPackage = null;

    /**
     * Essential system packages that are NEVER gated, held, or shielded —
     * Dot Round 7's precedence puts these first and makes them
     * NON-OVERRIDABLE: not by the main list, not by profiles, and not by
     * a backup import (they are computed here in code, never stored, so
     * no stored data can remove them). This is the same set the watcher's
     * never-lock list has always used; v1.3.1 makes it the single shared
     * definition so the lock path, the shield path, and the
     * notification-hold path all honour it identically.
     */
    public static boolean isEssential(Context ctx, String pkg) {
        if (pkg == null) return false;
        if (pkg.equals(ctx.getPackageName())) return true; // Cassidy Lock itself
        switch (pkg) {
            case "android":
            case "com.android.systemui":
            case "com.android.settings":
            case "com.android.permissioncontroller":
            case "com.google.android.permissioncontroller":
            case "com.android.packageinstaller":
            case "com.google.android.packageinstaller":
            case "com.android.dialer":
            case "com.google.android.dialer":
            case "com.samsung.android.dialer":
                return true;
            default:
                break;
        }
        String launcher = launcherPackage(ctx);
        return launcher != null && launcher.equals(pkg);
    }

    /** The device's default home/launcher package, resolved once and
     *  cached (a launcher change mid-session is picked up at the next
     *  process start — watcher restarts re-resolve it). */
    private static String launcherPackage(Context ctx) {
        String cached = cachedLauncherPackage;
        if (cached != null) return cached.isEmpty() ? null : cached;
        String found = null;
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = ctx.getPackageManager().resolveActivity(home, 0);
            if (ri != null && ri.activityInfo != null) {
                found = ri.activityInfo.packageName;
            }
        } catch (Exception ignored) {
            // No launcher resolvable — nothing extra is essential.
        }
        cachedLauncherPackage = found == null ? "" : found;
        return found;
    }

    /**
     * Effective-protection check for one package. Dot Round 7's
     * precedence, in order: (1) essential system exclusions
     * (non-overridable, above) → (2) the owner's exclusions → (3) trust,
     * only when positively verified → (4) active profiles / the main
     * list → then, downstream in Session, (5) per-app method/duration
     * and (6) session validation (policy-revision bound). Nothing in
     * this chain can bypass the AppGate admin gate (AUTH-03): profiles
     * govern protected apps only, never Cassidy Lock's own screens.
     */
    public static boolean isEffectivelyProtected(Context ctx, String pkg) {
        if (pkg == null) return false;
        if (isEssential(ctx, pkg)) return false;
        if (Prefs.isExcluded(ctx, pkg)) return false;
        Evaluation e = evaluate(ctx);
        return !e.trusted && e.effectiveProtected.contains(pkg);
    }

    private static boolean inWindow(int minute, int start, int end) {
        if (start == end) return true; // all day
        if (end > start) return minute >= start && minute < end;
        return minute >= start || minute < end; // wraps past midnight
    }

    /**
     * SSID of the Wi-Fi network the phone is connected to, or null when
     * not on Wi-Fi / not readable. On Android 13+ the unredacted SSID
     * needs the NEARBY_WIFI_DEVICES grant (declared neverForLocation);
     * without it the system returns "<unknown ssid>", which simply never
     * matches a profile — the feature degrades to "no Wi-Fi match",
     * never to a wrong match.
     */
    public static String currentSsid(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return null;
            WifiInfo info = wm.getConnectionInfo();
            if (info == null) return null;
            String ssid = info.getSSID();
            if (ssid == null) return null;
            ssid = ssid.replace("\"", "").trim();
            if (ssid.isEmpty() || "<unknown ssid>".equals(ssid)) return null;
            return ssid;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * MAC addresses of currently connected Bluetooth devices (GATT,
     * headset, A2DP profiles). On Android 12+ this needs the
     * BLUETOOTH_CONNECT grant; without it the query throws and we treat
     * it as "nothing connected" — again, no match rather than a wrong
     * match.
     */
    public static Set<String> connectedBluetooth(Context ctx) {
        Set<String> out = new HashSet<>();
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getApplicationContext()
                    .getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm == null) return out;
            int[] profiles = {BluetoothProfile.GATT, BluetoothProfile.HEADSET, BluetoothProfile.A2DP};
            for (int profile : profiles) {
                try {
                    for (android.bluetooth.BluetoothDevice d : bm.getConnectedDevices(profile)) {
                        if (d != null && d.getAddress() != null) out.add(d.getAddress());
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }
}
