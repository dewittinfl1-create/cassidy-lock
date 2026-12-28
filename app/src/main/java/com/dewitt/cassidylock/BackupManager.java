package com.dewitt.cassidylock;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypted backup / restore of Cassidy Lock's settings (v1.3.0).
 *
 * The backup contains the SETTINGS ONLY: protected list, per-app lock
 * methods, unlock duration, gate timeout, exclusions, feature toggles,
 * and the profiles. It deliberately does NOT contain the app password
 * hash, the recovery-code hash, selfies, or the unlock history — a
 * backup file must never become a credential file.
 *
 * Format: a JSON envelope {"app":"cassidy-lock-backup","v":1,"salt":…,
 * "iv":…,"data":…} where data is AES-256-GCM ciphertext of the settings
 * JSON, keyed by PBKDF2-HmacSHA256 (600,000 iterations, same cost as
 * the app password) over a passphrase the user chooses for the backup.
 * A wrong passphrase fails the GCM tag check — there is no partial
 * decrypt and no way to peek inside without it. Export/import go
 * through Android's document picker (Storage Access Framework), so no
 * storage permission is needed and the user picks where the file lives.
 *
 * v1.3.1 (Dot Round 7, M08 / DATA-01) — a restore must never be a
 * bypass:
 *  - the envelope version is checked (unknown versions are rejected,
 *    not best-effort parsed), and the envelope text is size-capped;
 *  - the GCM tag is verified (in decrypt) BEFORE anything is applied;
 *  - applySettings VALIDATES EVERYTHING FIRST — settings version, and
 *    every enum-like value against the exact set the UI itself can
 *    produce — and only then commits; a malformed file changes NOTHING
 *    (no partial writes);
 *  - a restore never switches ON a capability that needs its own
 *    informed consent: intruder selfies, notification holding, and
 *    instant (accessibility) detection are forced OFF by an import,
 *    and imported profiles start DISABLED — most importantly a trust
 *    profile in a backup can never silently activate and unlock
 *    everything. Device admin is not in the backup at all and is never
 *    touched by one;
 *  - existing credential verifiers (password, recovery code) are never
 *    in the backup and never modified by a restore; all sessions are
 *    invalidated by the restore (Session.lock()).
 *
 * v1.3.2 (Dot Round 9, C03 / DATA-02) — the restore is ONE logical
 * transaction: the prior configuration is snapshotted first, both
 * stores are written with single checked commits, and any commit
 * failure rolls the snapshot back and is reported truthfully —
 * success is claimed only after persistence verifies. (The import
 * file read also moved to a bounded buffered read in SecurityActivity:
 * InputStream.readNBytes is API 33+, this app supports API 26.)
 */
public final class BackupManager {

    private static final String ENVELOPE_APP = "cassidy-lock-backup";
    private static final int SALT_BYTES = 16;
    private static final int IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    private BackupManager() {}

    // ---- settings (de)serialization ----

    public static JSONObject buildSettings(Context ctx) throws Exception {
        JSONObject root = new JSONObject();
        root.put("v", 1);
        root.put("protected", toArray(Prefs.protectedApps(ctx)));
        root.put("excluded", toArray(Prefs.excludedApps(ctx)));
        root.put("appMethods", toArray(Prefs.appMethodOverrides(ctx)));
        root.put("defaultMethod", Prefs.defaultLockMethod(ctx));
        root.put("unlockDuration", Prefs.unlockDuration(ctx));
        root.put("gateTimeout", Prefs.gateTimeoutMinutes(ctx));
        root.put("lockOnScreenOff", Prefs.lockOnScreenOff(ctx));
        root.put("shield", Prefs.shieldEnabled(ctx));
        root.put("recentsCover", Prefs.recentsCoverEnabled(ctx));
        root.put("hideNotifications", Prefs.hideNotifications(ctx));
        root.put("a11yDetection", Prefs.a11yDetectionEnabled(ctx));
        root.put("inactivityMinutes", Prefs.inactivityMinutes(ctx));
        root.put("lockNewApps", Prefs.lockNewAppsEnabled(ctx));
        root.put("selfieEnabled", Prefs.selfieEnabled(ctx));
        JSONArray profiles = new JSONArray();
        for (Profiles.Profile p : Profiles.list(ctx)) {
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
            profiles.put(o);
        }
        root.put("profiles", profiles);
        return root;
    }

    /**
     * Note appended to the restore result so the owner hears, in the
     * restore flow itself, what an import deliberately did NOT do
     * (v1.3.1, M08).
     */
    public static final String RESTORE_SAFETY_NOTE =
            "For safety, a restore never switches on intruder selfies, notification "
                    + "holding, or instant detection, and imported profiles start "
                    + "disabled — re-enable them in Settings / Profiles if you want them.";

    /** Every restorable setting, parsed and validated (v1.3.2). */
    private static final class Holder {
        Set<String> protectedSet;
        Set<String> excludedSet;
        Set<String> methodOverrides;
        int defaultMethod;
        int unlockDuration;
        int gateTimeout;
        int inactivity;
        boolean lockOnScreenOff;
        boolean shield;
        boolean recentsCover;
        boolean hideNotifications;
        boolean a11yDetection;
        boolean selfie;
        boolean lockNewApps;
        List<Profiles.Profile> profiles;
    }

    /**
     * Parse + VALIDATE a settings object into a Holder (v1.3.1, M08):
     * the settings version and every enum-like value are checked
     * against the exact sets the app's own UI can produce — any failure
     * throws BEFORE a single setting is touched. Profile enabled flags
     * are carried as stored; the import path disables them itself.
     */
    private static Holder parse(JSONObject root) {
        if (root.optInt("v", -1) != 1) {
            throw new IllegalArgumentException(
                    "This backup's settings version isn't supported by this version of Cassidy Lock.");
        }
        Holder h = new Holder();
        h.defaultMethod = root.optInt("defaultMethod", Prefs.METHOD_BIOMETRIC);
        if (h.defaultMethod < Prefs.METHOD_BIOMETRIC || h.defaultMethod > Prefs.METHOD_TWO_STEP) {
            throw new IllegalArgumentException("Backup has an unknown default lock method.");
        }
        h.unlockDuration = root.optInt("unlockDuration", Prefs.DURATION_SCREEN_OFF);
        if (h.unlockDuration != Prefs.DURATION_IMMEDIATE
                && h.unlockDuration != Prefs.DURATION_SCREEN_OFF
                && h.unlockDuration != 1 && h.unlockDuration != 5 && h.unlockDuration != 15) {
            throw new IllegalArgumentException("Backup has an unknown unlock duration.");
        }
        h.gateTimeout = root.optInt("gateTimeout", Prefs.GATE_TIMEOUT_DEFAULT_MINUTES);
        if (h.gateTimeout != 0 && h.gateTimeout != 1 && h.gateTimeout != 5 && h.gateTimeout != 15) {
            throw new IllegalArgumentException("Backup has an unknown gate timeout.");
        }
        h.inactivity = root.optInt("inactivityMinutes", 0);
        if (h.inactivity != 0 && h.inactivity != 5 && h.inactivity != 15 && h.inactivity != 30) {
            throw new IllegalArgumentException("Backup has an unknown inactivity timeout.");
        }
        h.protectedSet = toSet(root.optJSONArray("protected"));
        h.excludedSet = toSet(root.optJSONArray("excluded"));
        h.methodOverrides = toSet(root.optJSONArray("appMethods"));
        h.lockOnScreenOff = root.optBoolean("lockOnScreenOff", true);
        h.shield = root.optBoolean("shield", true);
        h.recentsCover = root.optBoolean("recentsCover", true);
        h.hideNotifications = root.optBoolean("hideNotifications", false);
        h.a11yDetection = root.optBoolean("a11yDetection", false);
        h.selfie = root.optBoolean("selfieEnabled", false);
        h.lockNewApps = root.optBoolean("lockNewApps", true);
        h.profiles = new ArrayList<>();
        JSONArray arr = root.optJSONArray("profiles");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Profiles.Profile p = new Profiles.Profile();
                p.id = o.optLong("id", System.currentTimeMillis() + i);
                p.name = o.optString("name", "");
                p.enabled = o.optBoolean("enabled", true);
                p.daysMask = clamp(o.optInt("days", 0x7F), 0, 0x7F);
                p.startMin = clamp(o.optInt("start", 0), 0, 1439);
                p.endMin = clamp(o.optInt("end", 0), 0, 1439);
                p.ssids = toSet(o.optJSONArray("ssids"));
                p.btAddrs = toSet(o.optJSONArray("bt"));
                p.pkgs = toSet(o.optJSONArray("pkgs"));
                h.profiles.add(p);
            }
        }
        return h;
    }

    /**
     * Write a Holder as ONE logical transaction (v1.3.2, C03 /
     * DATA-02): the prefs store is written by a single Editor commit
     * and the profiles store by a single commit, each with its result
     * checked. SharedPreferences offers no cross-store atomic commit;
     * the transaction guarantee is completed by the caller's snapshot
     * rollback (see applySettings) — a failure anywhere triggers a
     * full restore of the prior configuration, and the outcome is
     * reported truthfully either way.
     */
    private static boolean writeAll(Context ctx, Holder h) {
        boolean prefsOk = Prefs.applyRestoredSettings(ctx,
                h.protectedSet, h.excludedSet, h.methodOverrides,
                h.defaultMethod, h.unlockDuration, h.gateTimeout,
                h.lockOnScreenOff, h.shield, h.recentsCover,
                h.hideNotifications, h.a11yDetection, h.selfie,
                h.inactivity, h.lockNewApps);
        if (!prefsOk) return false;
        return Profiles.saveSync(ctx, h.profiles);
    }

    /**
     * Apply a decrypted settings object as ONE logical transaction
     * (v1.3.2, C03). Sequence: validate everything (parse) → snapshot
     * the CURRENT configuration → apply the import transformations →
     * commit both stores with checked results → on ANY commit failure,
     * roll back to the snapshot and throw a truthful error. The
     * existing configuration therefore remains recoverable if
     * persistence fails, and success is reported only after both
     * commits verify. Returns the safety note for display.
     */
    public static String applySettings(Context ctx, JSONObject root) {
        Holder imported = parse(root);

        // Snapshot the prior configuration for rollback (buildSettings
        // reads the live state; parse validates it straight back).
        Holder snapshot;
        try {
            snapshot = parse(buildSettings(ctx));
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Restore stopped before it started: the current settings "
                            + "couldn't be read for safekeeping. Nothing was changed.");
        }

        // Import transformations (v1.3.1, M08): capabilities that need
        // their own informed, in-person consent are NEVER switched on
        // by an import, and imported profiles start DISABLED — an
        // enabled trust profile in a backup file must never silently
        // unlock everything on restore.
        imported.hideNotifications = false;
        imported.a11yDetection = false;
        imported.selfie = false;
        for (Profiles.Profile p : imported.profiles) {
            p.enabled = false;
        }

        if (!writeAll(ctx, imported)) {
            // Commit failure: put the prior configuration back, in
            // full, and say exactly what happened (DATA-02).
            boolean rolledBack = writeAll(ctx, snapshot);
            if (rolledBack) {
                throw new IllegalStateException(
                        "The restore failed while saving and was rolled back — "
                                + "your previous settings are unchanged.");
            }
            throw new IllegalStateException(
                    "The restore failed while saving AND the automatic rollback "
                            + "also failed. Check your settings before relying on them.");
        }

        // The whole configuration changed under one transaction: one
        // policy-epoch advance for the restore as a whole, and every
        // live unlock dies with it.
        Session.notePolicyMutation(ctx);
        Session.lock();
        return RESTORE_SAFETY_NOTE;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static JSONArray toArray(Set<String> set) {
        JSONArray arr = new JSONArray();
        if (set != null) {
            for (String v : set) arr.put(v);
        }
        return arr;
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

    // ---- encryption envelope ----

    public static String encrypt(String passphrase, String plaintext) throws Exception {
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(passphrase, salt), new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] data = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        JSONObject envelope = new JSONObject();
        envelope.put("app", ENVELOPE_APP);
        envelope.put("v", 1);
        envelope.put("salt", Base64.encodeToString(salt, Base64.NO_WRAP));
        envelope.put("iv", Base64.encodeToString(iv, Base64.NO_WRAP));
        envelope.put("data", Base64.encodeToString(data, Base64.NO_WRAP));
        return envelope.toString(2);
    }

    /** Hard cap on the envelope text (v1.3.1, M08) — a settings backup
     *  is a few KB; anything near this size is not one of ours. */
    private static final int MAX_ENVELOPE_CHARS = 1_000_000;

    /** Throws on a wrong passphrase or a file that is not one of our backups. */
    public static String decrypt(String passphrase, String envelopeText) throws Exception {
        if (envelopeText == null || envelopeText.length() > MAX_ENVELOPE_CHARS) {
            throw new IllegalArgumentException("That file is too large to be a Cassidy Lock backup.");
        }
        JSONObject envelope = new JSONObject(envelopeText);
        if (!ENVELOPE_APP.equals(envelope.optString("app", ""))) {
            throw new IllegalArgumentException("Not a Cassidy Lock backup file.");
        }
        if (envelope.optInt("v", -1) != 1) {
            throw new IllegalArgumentException(
                    "This backup was made by a different version of Cassidy Lock and can't be read here.");
        }
        byte[] salt = Base64.decode(envelope.getString("salt"), Base64.NO_WRAP);
        byte[] iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP);
        byte[] data = Base64.decode(envelope.getString("data"), Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(passphrase, salt), new GCMParameterSpec(GCM_TAG_BITS, iv));
        return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
    }

    private static SecretKeySpec key(String passphrase, byte[] salt) {
        byte[] keyBytes = PasswordManager.deriveRaw(passphrase, salt);
        return new SecretKeySpec(keyBytes, "AES");
    }
}
