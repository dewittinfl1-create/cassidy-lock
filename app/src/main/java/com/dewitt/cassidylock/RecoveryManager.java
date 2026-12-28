package com.dewitt.cassidylock;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Offline recovery code (v1.3.0): the escape hatch for a forgotten app
 * password that v1 honestly lacked.
 *
 * The user creates the code inside Cassidy Lock (behind the gate): the
 * app generates a 12-character code from an unambiguous alphabet
 * (no 0/O, 1/I/L), shows it ONCE for the user to write down or save in
 * their password manager, and stores ONLY a salted PBKDF2-HmacSHA256
 * hash (same 600k iterations as the app password) of the normalized
 * code. The code never leaves the device — there is no account, no
 * server, no email reset; that is the point of "offline".
 *
 * Entering the code correctly on the recovery screen arms a one-time,
 * 10-minute window in which the gate's setup flow may replace the app
 * password (Prefs.armRecoveryReset). Verification shares the app
 * password's persistent throttling (PasswordManager.recordFailure), so
 * the code cannot be brute-forced at the prompt.
 */
public final class RecoveryManager {

    private static final String STORE = "recovery";
    private static final String KEY_SALT = "salt";
    private static final String KEY_HASH = "hash";
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int CODE_LENGTH = 12;
    private static final int SALT_BYTES = 16;

    private RecoveryManager() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    public static boolean hasCode(Context ctx) {
        return prefs(ctx).contains(KEY_HASH);
    }

    /**
     * Generate a fresh recovery code, store only its hash, and return
     * the plaintext for one-time display. Any previous code is replaced.
     * Returns NULL if the verifier could not be durably committed
     * (v1.3.2, C03 / DATA-02): showing the owner a code that was never
     * actually stored would strand them — a failed write is reported
     * as a failure, never dressed up as a success.
     */
    public static String generate(Context ctx) {
        SecureRandom random = new SecureRandom();
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < CODE_LENGTH; i++) {
            raw.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        String code = raw.toString();
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] hash = PasswordManager.deriveRaw(normalize(code), salt);
        SharedPreferences p = prefs(ctx);
        String oldSalt = p.getString(KEY_SALT, null);
        String oldHash = p.getString(KEY_HASH, null);
        boolean committed = p.edit()
                .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                .commit();
        if (!committed) {
            // v1.3.3 (Dot Round 10, C03 credential consistency — the
            // same defect as PasswordManager.setPassword): the failed
            // commit still updated the in-memory map, so without this
            // restore the OLD code would stop working in this process
            // (replaced by a code nobody was ever shown) and silently
            // revive on restart. Restore the previous verifier so the
            // state matches the "nothing was changed" report.
            SharedPreferences.Editor restore = p.edit();
            if (oldHash == null) {
                restore.remove(KEY_SALT).remove(KEY_HASH);
            } else {
                restore.putString(KEY_SALT, oldSalt)
                        .putString(KEY_HASH, oldHash);
            }
            restore.commit();
            return null;
        }
        // Replacing the recovery verifier is a credential/policy
        // change (M02): advance the epoch immediately.
        Session.notePolicyMutation(ctx);
        // Display form: grouped in fours for readability.
        return code.substring(0, 4) + "-" + code.substring(4, 8) + "-" + code.substring(8, 12);
    }

    /** True if the entered code matches the stored hash. */
    public static boolean verify(Context ctx, String candidate) {
        return verifyDetailed(ctx, candidate) == PasswordManager.VerifyResult.MATCH;
    }

    /**
     * Three-way verification (Dot Round 7, M04): an internal failure
     * (PBKDF2 provider error, corrupt stored verifier) is ERROR —
     * distinct from a wrong code — so the caller can deny WITHOUT
     * counting the attempt against the shared throttling and without
     * treating an internal problem as a guessing attack.
     */
    public static PasswordManager.VerifyResult verifyDetailed(Context ctx, String candidate) {
        if (candidate == null) return PasswordManager.VerifyResult.MISMATCH;
        try {
            SharedPreferences p = prefs(ctx);
            String saltB64 = p.getString(KEY_SALT, null);
            String hashB64 = p.getString(KEY_HASH, null);
            if (saltB64 == null || hashB64 == null) {
                return PasswordManager.VerifyResult.ERROR;
            }
            byte[] salt;
            byte[] expected;
            try {
                salt = Base64.decode(saltB64, Base64.NO_WRAP);
                expected = Base64.decode(hashB64, Base64.NO_WRAP);
            } catch (IllegalArgumentException e) {
                return PasswordManager.VerifyResult.ERROR;
            }
            if (salt.length == 0 || expected.length == 0) {
                return PasswordManager.VerifyResult.ERROR;
            }
            byte[] actual;
            try {
                actual = PasswordManager.deriveRaw(normalize(candidate), salt);
            } catch (RuntimeException e) {
                return PasswordManager.VerifyResult.ERROR;
            }
            return MessageDigest.isEqual(expected, actual)
                    ? PasswordManager.VerifyResult.MATCH : PasswordManager.VerifyResult.MISMATCH;
        } catch (Exception e) {
            return PasswordManager.VerifyResult.ERROR;
        }
    }

    /** Fingerprint of the current recovery verifier (see
     *  PasswordManager.verifierFingerprint): replacing or removing the
     *  recovery code is a credential change and must change the policy
     *  revision (M02). */
    public static String verifierFingerprint(Context ctx) {
        try {
            String h = prefs(ctx).getString(KEY_HASH, null);
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    public static void clear(Context ctx) {
        prefs(ctx).edit().clear().apply();
        // Removing the recovery verifier is a policy change too (M02).
        Session.notePolicyMutation(ctx);
    }

    /** Codes compare without dashes, spaces, or case. */
    private static String normalize(String code) {
        return code.replace("-", "").replace(" ", "").trim().toUpperCase();
    }
}
