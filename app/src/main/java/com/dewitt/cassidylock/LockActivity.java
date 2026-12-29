package com.dewitt.cassidylock;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;

import java.util.concurrent.Executor;

/**
 * The lock screen: a dedicated Activity (singleInstance, noHistory,
 * excluded from Recents) that hosts the system BiometricPrompt.
 *
 * Authentication is deliberately NOT hosted in an overlay window:
 * BiometricPrompt is designed for an Activity/Fragment host, and overlay
 * hosts cause focus fights and broken prompts (on Samsung's ultrasonic
 * sensor, calling authenticate() before the window has focus can fail
 * silently with ERROR_CANCELED — so the prompt is launched only from
 * onWindowFocusChanged(true)).
 *
 * v1.3.0 — PER-APP LOCK METHODS. Each protected app unlocks by its own
 * method (Prefs.lockMethod: the per-app override, else the default):
 *  - BIOMETRIC: fingerprint/face (BIOMETRIC_WEAK — Samsung face unlock
 *    is classified WEAK; STRONG-only would silently never offer it).
 *    Per Chris's standing spec, the app password stays reachable as the
 *    fallback button, and is the only path when biometrics are
 *    unavailable or locked out.
 *  - PASSWORD: the self-created app password only; no prompt is shown.
 *  - TWO_STEP: fingerprint/face first, THEN the app password; both must
 *    succeed. If biometrics are unusable, the unlock is DENIED — two-step
 *    never drops to password-only (v1.3.1, Dot Round 7 M01 / AUTH-01:
 *    no unavailable factor may turn into successful authentication, and
 *    "explaining" a downgrade does not make it acceptable). The screen
 *    says so plainly and points at the explicit route that remains:
 *    open Cassidy Lock (admin gate, password-only by design) and change
 *    the app's method there.
 *
 * Failed attempts (unrecognized biometric, wrong password) trigger an
 * intruder selfie (front camera, if enabled and permitted) and are
 * written to the unlock history. Back press goes Home, never into the
 * locked app.
 */
public class LockActivity extends FragmentActivity {

    public static final String EXTRA_PACKAGE = "target_package";

    private String targetPkg;
    private int sessionGeneration;
    /** Id of the Session pending request this lock screen armed for its
     *  target (v1.2.1). A completion must present this id; deselecting
     *  the target, locking everything, or pausing cancels it, so a stale
     *  prompt can never bank an unlock after the world has changed. */
    private long authRequestId = Session.NO_REQUEST;
    private boolean promptLaunched = false;
    private boolean biometricUsable = false;
    /** v1.3.4: this instance actually completed an unlock (its own
     *  Session.unlock call succeeded). The dismissal reporting uses
     *  it to tell a genuine bail-out — gate left while the target
     *  stayed locked — apart from the happy path when reporting the
     *  dismissal to the watcher (LockWatchService.noteGateDismissed).
     *  v1.3.5: the report is made from onStop as well as onDestroy —
     *  see reportDismissalIfBailout. */
    private boolean unlockedHere = false;
    /** This target's lock method (v1.3.0). */
    private int method = Prefs.METHOD_BIOMETRIC;
    /** Two-step progress: false = still on step 1 (biometric),
     *  true = biometric satisfied, password is the remaining step. */
    private boolean stepOneDone = false;
    /** v1.3.1 (M01): two-step was selected but its first factor is
     *  unavailable — the unlock is denied outright; no password-only
     *  completion path exists in this state. */
    private boolean factorDenied = false;

    private TextView statusText;
    private TextView errorText;
    private Button biometricButton;
    private Button usePasswordButton;
    private LinearLayout passwordSection;
    private EditText passwordField;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Never sit on top of the phone's own keyguard: if the device itself
        // is locked, step aside; the watcher re-evaluates the foreground app
        // after the user unlocks the phone.
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isDeviceLocked()) {
            finish();
            return;
        }
        // The lock screen never appears in screenshots or screen recordings.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_lock);
        SystemBarInsets.applyToContentRoot(this);
        bindViews();
        applyTarget(getIntent());
    }

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        promptLaunched = false;
        stepOneDone = false;
        factorDenied = false;
        unlockedHere = false;
        applyTarget(intent);
        // If we already have focus (reused instance), prompt right away.
        if (hasWindowFocus()) {
            maybeLaunchPrompt();
        }
    }

    private void bindViews() {
        statusText = findViewById(R.id.lockStatus);
        errorText = findViewById(R.id.lockError);
        biometricButton = findViewById(R.id.btnBiometric);
        usePasswordButton = findViewById(R.id.btnUsePassword);
        passwordSection = findViewById(R.id.passwordSection);
        passwordField = findViewById(R.id.lockPassword);

        biometricButton.setOnClickListener(v -> {
            promptLaunched = true;
            launchPrompt();
        });
        usePasswordButton.setOnClickListener(v -> showPasswordSection());
        findViewById(R.id.btnPasswordUnlock).setOnClickListener(v -> tryPassword());
        findViewById(R.id.btnHome).setOnClickListener(v -> goHome());
    }

    private void applyTarget(Intent intent) {
        targetPkg = intent.getStringExtra(EXTRA_PACKAGE);
        sessionGeneration = Session.generation();
        method = Prefs.lockMethod(this, targetPkg);

        if (targetPkg == null || Session.isUnlocked(this, targetPkg)
                || !Profiles.isEffectivelyProtected(this, targetPkg)) {
            finish();
            return;
        }

        // Arm the pending authentication request for this target
        // (v1.2.1): completions below must present this request id while
        // the captured generation is still current. Arming supersedes
        // any earlier still-pending request for the same package.
        authRequestId = Session.beginRequest(this, targetPkg);

        String label = targetPkg;
        Drawable icon = null;
        try {
            PackageManager pm = getPackageManager();
            label = pm.getApplicationLabel(pm.getApplicationInfo(targetPkg, 0)).toString();
            icon = pm.getApplicationIcon(targetPkg);
        } catch (Exception ignored) {
        }
        ((TextView) findViewById(R.id.lockAppName)).setText(label + " is locked");
        ImageView iconView = findViewById(R.id.lockAppIcon);
        if (icon != null) {
            iconView.setImageDrawable(icon);
        }

        int can = BiometricManager.from(this)
                .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK);
        biometricUsable = can == BiometricManager.BIOMETRIC_SUCCESS;

        if (method == Prefs.METHOD_PASSWORD) {
            // Password-only app: no biometric UI at all.
            biometricUsable = false;
            biometricButton.setVisibility(View.GONE);
            usePasswordButton.setVisibility(View.GONE);
            statusText.setText("This app unlocks with your Cassidy Lock password.");
            showPasswordSection();
            return;
        }

        biometricButton.setVisibility(biometricUsable ? View.VISIBLE : View.GONE);
        if (!biometricUsable) {
            if (method == Prefs.METHOD_TWO_STEP) {
                // v1.3.1 (M01): step 1 cannot run, so this unlock is
                // DENIED. Two-step means both factors; the password
                // alone must never carry it. No password section, no
                // completion path — the explicit route that remains is
                // the admin gate (see denyTwoStep()).
                denyTwoStep();
            } else {
                // Biometric method with no usable biometrics: the app
                // password is the fallback path (Chris's standing spec —
                // it is also the only path under biometric lockout).
                statusText.setText("Fingerprint / face unlock isn't available right now. "
                        + "Use your Cassidy Lock password.");
                showPasswordSection();
            }
        } else {
            if (method == Prefs.METHOD_TWO_STEP) {
                // v1.3.1 (M01): the "use password instead" shortcut must
                // NOT exist before step 1 completes — it would let the
                // password alone satisfy a two-factor requirement. The
                // password section appears only after biometric success
                // (the success callback shows it directly).
                usePasswordButton.setVisibility(View.GONE);
            }
            statusText.setText(method == Prefs.METHOD_TWO_STEP
                    ? "Two-step unlock: fingerprint or face first, then your app password."
                    : "Unlock with fingerprint or face — or use your app password instead.");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // v1.3.3 (Dot Round 10, C04): confirm to the watcher that the
        // authentication Activity actually BECAME AVAILABLE. A
        // startActivity() that returned without throwing is not proof
        // — Android can silently block a background launch — so this
        // resume, not the dispatch, is what closes the watcher's
        // launch-failure episode for this target+generation.
        if (targetPkg != null) {
            LockWatchService.noteAuthAppeared(targetPkg, sessionGeneration);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            maybeLaunchPrompt();
        }
    }

    private void maybeLaunchPrompt() {
        if (!promptLaunched && biometricUsable && !stepOneDone && !factorDenied
                && method != Prefs.METHOD_PASSWORD
                && !Session.isUnlocked(this, targetPkg)) {
            promptLaunched = true;
            launchPrompt();
        }
    }

    /**
     * v1.3.1 (Dot Round 7, M01): two-step was selected but factor one
     * (fingerprint/face) cannot run. The unlock is denied — no password
     * section is shown and no completion path exists on this screen.
     * The explicit route that remains is the owner's own admin gate:
     * Cassidy Lock's settings are password-gated by design, so the
     * owner can open Cassidy Lock and change this app's method there.
     * That is an authenticated policy change, not a downgrade of this
     * request.
     */
    private void denyTwoStep() {
        factorDenied = true;
        biometricUsable = false;
        biometricButton.setVisibility(View.GONE);
        usePasswordButton.setVisibility(View.GONE);
        statusText.setText("This app is set to two-step unlock, which needs fingerprint "
                + "or face first — and that isn't available right now. Two-step never "
                + "drops to password-only, so this app stays locked. If you need a "
                + "different way in, open Cassidy Lock and change this app's unlock "
                + "method in the app list.");
    }

    private void launchPrompt() {
        Executor executor = ContextCompat.getMainExecutor(this);
        BiometricPrompt prompt = new BiometricPrompt(this, executor,
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(
                            @NonNull BiometricPrompt.AuthenticationResult result) {
                        super.onAuthenticationSucceeded(result);
                        if (method == Prefs.METHOD_TWO_STEP && !stepOneDone) {
                            // Step 1 of 2 done — the pending request stays
                            // armed; the password step completes it.
                            stepOneDone = true;
                            biometricButton.setVisibility(View.GONE);
                            statusText.setText("Fingerprint / face accepted. "
                                    + "Now enter your Cassidy Lock password to finish.");
                            showPasswordSection();
                            return;
                        }
                        completeUnlock("Fingerprint/face");
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                        super.onAuthenticationError(errorCode, errString);
                        switch (errorCode) {
                            case BiometricPrompt.ERROR_NEGATIVE_BUTTON:
                                if (method == Prefs.METHOD_BIOMETRIC && !stepOneDone) {
                                    // The negative button is "Use password"
                                    // for the biometric method (the standing
                                    // escape hatch).
                                    showPasswordSection();
                                } else {
                                    goHome();
                                }
                                break;
                            case BiometricPrompt.ERROR_LOCKOUT:
                                // Temporary biometric lockout (too many
                                // tries): the factor itself returns after
                                // the system cooldown.
                                if (method == Prefs.METHOD_TWO_STEP && !stepOneDone) {
                                    // v1.3.1 (M01): still no password-only
                                    // completion for two-step — deny for
                                    // now and offer the factor itself
                                    // again once the cooldown passes.
                                    promptLaunched = false;
                                    biometricButton.setVisibility(View.VISIBLE);
                                    statusText.setText("Too many fingerprint / face tries — "
                                            + "it's paused for a bit. Two-step never drops to "
                                            + "password-only, so wait a moment, then tap the "
                                            + "button to try fingerprint / face again.");
                                } else if (method == Prefs.METHOD_BIOMETRIC) {
                                    // Chris's standing spec: under
                                    // biometric lockout the app password
                                    // is the explicit fallback path.
                                    biometricUsable = false;
                                    biometricButton.setVisibility(View.GONE);
                                    statusText.setText("Fingerprint / face unlock isn't available "
                                            + "right now. Use your Cassidy Lock password.");
                                    showPasswordSection();
                                }
                                break;
                            case BiometricPrompt.ERROR_LOCKOUT_PERMANENT:
                            case BiometricPrompt.ERROR_HW_UNAVAILABLE:
                            case BiometricPrompt.ERROR_HW_NOT_PRESENT:
                            case BiometricPrompt.ERROR_NO_BIOMETRICS:
                            case BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL:
                                biometricUsable = false;
                                biometricButton.setVisibility(View.GONE);
                                if (method == Prefs.METHOD_TWO_STEP && !stepOneDone) {
                                    // v1.3.1 (M01): factor one is gone —
                                    // deny; never complete two-step on
                                    // the password alone.
                                    denyTwoStep();
                                } else if (method == Prefs.METHOD_BIOMETRIC) {
                                    statusText.setText("Fingerprint / face unlock isn't available "
                                            + "right now. Use your Cassidy Lock password.");
                                    showPasswordSection();
                                }
                                break;
                            case BiometricPrompt.ERROR_CANCELED:
                            case BiometricPrompt.ERROR_USER_CANCELED:
                                statusText.setText("Unlock cancelled. Tap the button to try again.");
                                promptLaunched = false;
                                break;
                            default:
                                statusText.setText(errString);
                                promptLaunched = false;
                                break;
                        }
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        super.onAuthenticationFailed();
                        statusText.setText("Not recognized. Try again.");
                        onFailedAttempt();
                    }
                });

        String negative = (method == Prefs.METHOD_BIOMETRIC)
                ? "Use password" : "Cancel";
        BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock app")
                .setSubtitle("Cassidy Lock — " + Prefs.unlockDurationHint(this))
                .setNegativeButtonText(negative)
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                .build();
        prompt.authenticate(info);
    }

    /** A failed authentication attempt: history + intruder selfie. */
    private void onFailedAttempt() {
        HistoryLog.record(this, HistoryLog.UNLOCK_FAILED, targetPkg,
                Prefs.lockMethodName(method));
        IntruderCam.capture(this, targetPkg);
    }

    /**
     * Shared completion path for every successful authentication:
     * re-validate the world (v1.2.1 completion-time checks, now against
     * the profile-aware effective protection), let Session.unlock make
     * the atomic decision, log it, and leave.
     */
    private void completeUnlock(String how) {
        if (Profiles.isEffectivelyProtected(this, targetPkg)) {
            boolean unlocked = Session.unlock(this, targetPkg, sessionGeneration, authRequestId);
            if (unlocked) {
                unlockedHere = true;
                HistoryLog.record(this, HistoryLog.UNLOCK,
                        targetPkg, how + " · " + Prefs.lockMethodName(method));
            }
        }
        finish();
    }

    private void showPasswordSection() {
        passwordSection.setVisibility(View.VISIBLE);
        usePasswordButton.setVisibility(View.GONE);
        passwordField.requestFocus();
    }

    private void tryPassword() {
        // v1.3.1 (M01, defense in depth): a two-step unlock may only
        // reach the password step AFTER its biometric step succeeded in
        // this same request. The UI never offers the password section
        // before that; this guard makes the completion path itself
        // refuse even if a future UI change re-exposed it.
        if (method == Prefs.METHOD_TWO_STEP && !stepOneDone) {
            errorText.setText("Two-step unlock: fingerprint or face comes first.");
            return;
        }
        long waitMs = PasswordManager.throttleRemainingMs(this);
        if (waitMs > 0) {
            errorText.setText("Too many wrong tries. Wait "
                    + Math.max(1, waitMs / 1000) + " seconds and try again.");
            return;
        }
        String candidate = passwordField.getText().toString();
        PasswordManager.VerifyResult result = PasswordManager.verifyDetailed(this, candidate);
        if (result == PasswordManager.VerifyResult.MATCH) {
            PasswordManager.recordSuccess(this);
            completeUnlock(method == Prefs.METHOD_TWO_STEP && stepOneDone
                    ? "Two-step" : "Password");
        } else if (result == PasswordManager.VerifyResult.ERROR) {
            // Internal failure (PBKDF2 provider / corrupt verifier): NOT a
            // wrong password — distinct message, no failure recorded.
            errorText.setText("Something went wrong checking your password (internal error). "
                    + "That was not counted as a wrong try — please try again.");
            passwordField.setText("");
        } else {
            PasswordManager.recordFailure(this);
            onFailedAttempt();
            passwordField.setText("");
            long nowWaiting = PasswordManager.throttleRemainingMs(this);
            if (nowWaiting > 0) {
                errorText.setText("Wrong password. Too many wrong tries — wait "
                        + Math.max(1, nowWaiting / 1000) + " seconds.");
            } else {
                errorText.setText("Wrong password. Try again.");
            }
        }
    }

    @Override
    protected void onStop() {
        // v1.3.5: leaving the foreground is a bail-out too, and it is
        // the route Chris actually takes (field report, Dec 28, 2026):
        // cancel the prompt with Back, then press HOME from the retry
        // state "just to get rid of it". This activity is then STOPPED,
        // not destroyed — singleInstance + noHistory teardown is not
        // delivered on that route on his device — so the v1.3.4
        // onDestroy dismissal note never landed, the watcher never
        // settled the episode, and its Recents cover slammed the
        // shield over the Home screen he had deliberately landed on,
        // where it kept resurfacing until a phone restart. onStop IS
        // delivered on every foreground loss — Home, Recents, app
        // switch, screen off — so the dismissal is reported here, at
        // the moment the gate actually leaves the user. The system
        // BiometricPrompt does NOT stop its host activity (the prompt
        // is a system window over it; the host only loses window
        // focus), so this cannot fire while a prompt is merely up.
        reportDismissalIfBailout();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        // This lock screen is gone: its armed request must not outlive
        // it (a success already consumed it inside Session.unlock, so
        // this is a no-op on the happy path).
        Session.cancelPending(targetPkg);
        // v1.3.4: a teardown WITHOUT an unlock is a bail-out — the
        // user backed out of the gate to Home (Back never enters the
        // locked app), or the screen was dismissed some other way,
        // while the target stayed locked. Tell the watcher, so its
        // Recents cover SETTLES for this locked episode instead of
        // slamming the black shield over the Home screen the user
        // just landed on. Only the cover is settled; the target stays
        // locked and its next open shows the normal gate.
        // v1.3.5: the same report now also fires from onStop (the
        // foreground-loss route above, which is the one Chris's
        // escape actually travels); the note is idempotent, so
        // reporting from both lifecycle points is harmless.
        reportDismissalIfBailout();
        super.onDestroy();
    }

    /**
     * Report a bail-out to the watcher: this gate is leaving (or has
     * left) the foreground WITHOUT an unlock — the user backed out of
     * the prompt, pressed Home from the retry state, switched away via
     * Recents, or the screen was dismissed some other way, while the
     * target stayed locked. The watcher settles the Recents cover for
     * the target's locked episode and stamps the dismissal, so no
     * shield can cover the launcher/Recents for this episode again
     * and any shield already raised retires itself (see
     * ShieldActivity). Only the cover is settled; the target stays
     * locked and its next open shows the normal gate. (If this
     * instance is going away because the target got unlocked — here
     * or another way — the checks keep the note from firing at all.)
     */
    private void reportDismissalIfBailout() {
        if (targetPkg != null && !unlockedHere
                && !Session.isUnlocked(this, targetPkg)) {
            LockWatchService.noteGateDismissed(targetPkg);
        }
    }

    private void goHome() {
        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        home.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(home);
        finish();
    }

    @Override
    public void onBackPressed() {
        // Back never drops the user into the locked app — it goes Home.
        goHome();
    }
}
