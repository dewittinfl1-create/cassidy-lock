package com.dewitt.cassidylock;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.KeySpec;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Stores the user's self-created Cassidy Lock password ONLY as a salted
 * PBKDF2-HmacSHA256 hash (600,000 iterations, per current OWASP guidance).
 * The plaintext password is never written anywhere. No Keystore pepper and
 * no biometric CryptoObject binding — deliberately: for a single-user
 * offline app, a backup password that can silently die with the Keystore
 * is a bigger risk than the extraction scenario a pepper defends against.
 *
 * Because a short password has a small search space even with a slow hash,
 * verification attempts are throttled persistently with exponential
 * backoff (stored here, survives process death).
 */
public final class PasswordManager {

    public static final int MIN_LENGTH = 6;
    private static final String STORE = "vault";
    private static final String KEY_SALT = "salt";
    private static final String KEY_HASH = "hash";
    private static final String KEY_FAIL_COUNT = "fail_count";
    private static final String KEY_THROTTLE_UNTIL = "throttle_until";
    private static final int ITERATIONS = 600_000;
    private static final int KEY_BITS = 256;
    private static final int SALT_BYTES = 16;

    /** Failures tolerated before throttling starts. */
    private static final int FREE_FAILURES = 3;
    private static final long BASE_DELAY_MS = 30_000;
    private static final long MAX_DELAY_MS = 15 * 60_000;

    private PasswordManager() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    public static boolean hasPassword(Context ctx) {
        return prefs(ctx).contains(KEY_HASH);
    }

    /**
     * Replace the stored verifier. Returns TRUE only if the new
     * verifier was durably committed (v1.3.2, C03 / DATA-02): the
     * write is a single synchronous commit() whose result is checked —
     * a failed credential write must never be reported, or acted on,
     * as a success. A PBKDF2 provider failure still throws (callers
     * already distinguish that internal error). On a successful
     * replacement the policy epoch advances immediately (credential
     * replacement is a policy change, M02).
     *
     * v1.3.3 (Dot Round 10, C03 credential consistency): a checked
     * commit() result alone does NOT make a failure consistent.
     * SharedPreferences applies an edit to its IN-MEMORY map before
     * the disk write is attempted, so a commit() that returns false
     * (disk failure) leaves this process accepting the NEW password
     * while the disk still holds the OLD one — the exact opposite of
     * what both callers then tell the owner ("your old password is
     * still in place") — and a process restart would silently revert
     * the credential to the old one. For a recovery RESET, whose whole
     * premise is that the old password is forgotten, that sequence can
     * strand the owner. So the previous verifier (and throttle state)
     * is snapshotted before the write, and on failure it is restored
     * with a second commit: the restore's in-memory update lands
     * regardless of the disk outcome, so after a failed write the
     * in-memory map, the disk, the behaviour of verify(), and the
     * caller's report all agree on ONE credential — the old one.
     */
    public static boolean setPassword(Context ctx, String password) {
        SharedPreferences p = prefs(ctx);
        String oldSalt = p.getString(KEY_SALT, null);
        String oldHash = p.getString(KEY_HASH, null);
        boolean hadFails = p.contains(KEY_FAIL_COUNT);
        int oldFails = p.getInt(KEY_FAIL_COUNT, 0);
        boolean hadThrottle = p.contains(KEY_THROTTLE_UNTIL);
        long oldThrottle = p.getLong(KEY_THROTTLE_UNTIL, 0);
        byte[] salt = new byte[SALT_BYTES];
        new SecureRandom().nextBytes(salt);
        byte[] hash = derive(password, salt);
        boolean committed = p.edit()
                .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                .remove(KEY_FAIL_COUNT)
                .remove(KEY_THROTTLE_UNTIL)
                .commit();
        if (!committed) {
            // Roll the in-memory map back to the snapshotted state
            // (see the method doc): after this, the OLD credential is
            // what this process accepts, matching the disk and the
            // failure the caller is about to report.
            SharedPreferences.Editor restore = p.edit();
            if (oldHash == null) {
                restore.remove(KEY_SALT).remove(KEY_HASH);
            } else {
                restore.putString(KEY_SALT, oldSalt)
                        .putString(KEY_HASH, oldHash);
            }
            if (hadFails) {
                restore.putInt(KEY_FAIL_COUNT, oldFails);
            } else {
                restore.remove(KEY_FAIL_COUNT);
            }
            if (hadThrottle) {
                restore.putLong(KEY_THROTTLE_UNTIL, oldThrottle);
            } else {
                restore.remove(KEY_THROTTLE_UNTIL);
            }
            restore.commit();
            return false;
        }
        Session.notePolicyMutation(ctx);
        return true;
    }

    /**
     * Outcome of a verification attempt. ERROR is deliberately distinct
     * from MISMATCH (Dot Round 2 qualification i): a PBKDF2 provider
     * failure, corrupt/undecodable stored verifier, or storage exception
     * is an INTERNAL problem, not a wrong password — callers must show a
     * distinct diagnostic and must NOT count it as a failed attempt
     * (no {@link #recordFailure}). Both outcomes deny authentication.
     */
    public enum VerifyResult { MATCH, MISMATCH, ERROR }

    public static VerifyResult verifyDetailed(Context ctx, String candidate) {
        if (candidate == null) return VerifyResult.MISMATCH;
        try {
            SharedPreferences p = prefs(ctx);
            String saltB64 = p.getString(KEY_SALT, null);
            String hashB64 = p.getString(KEY_HASH, null);
            if (saltB64 == null || hashB64 == null) {
                // A verifier should exist whenever a caller verifies; its
                // absence means corrupt state, not a wrong guess.
                return VerifyResult.ERROR;
            }
            byte[] salt;
            byte[] expected;
            try {
                salt = Base64.decode(saltB64, Base64.NO_WRAP);
                expected = Base64.decode(hashB64, Base64.NO_WRAP);
            } catch (IllegalArgumentException e) {
                return VerifyResult.ERROR; // stored verifier is corrupt
            }
            if (salt.length == 0 || expected.length == 0) {
                return VerifyResult.ERROR;
            }
            byte[] actual;
            try {
                actual = derive(candidate, salt);
            } catch (RuntimeException e) {
                return VerifyResult.ERROR; // PBKDF2 provider failure
            }
            return MessageDigest.isEqual(expected, actual)
                    ? VerifyResult.MATCH : VerifyResult.MISMATCH;
        } catch (Exception e) {
            return VerifyResult.ERROR;
        }
    }

    /** Boolean convenience wrapper; ERROR counts as "not verified". */
    public static boolean verify(Context ctx, String candidate) {
        return verifyDetailed(ctx, candidate) == VerifyResult.MATCH;
    }

    /**
     * Fingerprint of the CURRENT password verifier (the stored hash
     * itself — already a salted PBKDF2 output, safe to compare in
     * memory, never logged). Session.policyRevision mixes this in so
     * that replacing the password changes the policy revision and
     * thereby invalidates every live unlock session and pending
     * authentication request (Dot Round 7, M02: credential replacement
     * is a policy change). Empty string when no password exists.
     */
    public static String verifierFingerprint(Context ctx) {
        try {
            String h = prefs(ctx).getString(KEY_HASH, null);
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    // ---- Persistent exponential attempt throttling ----

    /** Milliseconds until another attempt is allowed; 0 if attempts are allowed now. */
    public static long throttleRemainingMs(Context ctx) {
        long until = prefs(ctx).getLong(KEY_THROTTLE_UNTIL, 0);
        return Math.max(0, until - System.currentTimeMillis());
    }

    public static void recordFailure(Context ctx) {
        SharedPreferences p = prefs(ctx);
        int fails = p.getInt(KEY_FAIL_COUNT, 0) + 1;
        SharedPreferences.Editor e = p.edit().putInt(KEY_FAIL_COUNT, fails);
        if (fails > FREE_FAILURES) {
            long delay = BASE_DELAY_MS;
            for (int i = FREE_FAILURES; i < fails && delay < MAX_DELAY_MS; i++) {
                delay = Math.min(delay * 2, MAX_DELAY_MS);
            }
            e.putLong(KEY_THROTTLE_UNTIL, System.currentTimeMillis() + delay);
        }
        e.apply();
    }

    public static void recordSuccess(Context ctx) {
        prefs(ctx).edit()
                .remove(KEY_FAIL_COUNT)
                .remove(KEY_THROTTLE_UNTIL)
                .apply();
    }

    /** Package-private raw derivation, shared with RecoveryManager so the
     *  recovery code is hashed with exactly the same cost parameters as
     *  the app password. */
    static byte[] deriveRaw(String password, byte[] salt) {
        return derive(password, salt);
    }

    private static byte[] derive(String password, byte[] salt) {
        try {
            KeySpec spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 unavailable", e);
        }
    }
}
