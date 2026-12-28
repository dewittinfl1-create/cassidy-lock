package com.dewitt.cassidylock;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

/**
 * Gates access to Cassidy Lock's own admin screens with the self-created app
 * password. Modes:
 *  - "setup": first run — create the password (entered twice), then
 *    immediately TEST-enter it once. Protection can only be switched on
 *    after that test entry succeeds, so a setup typo can never lock the
 *    user out of their own fallback.
 *  - "verify": enter the password to get in.
 * This password also serves as the fallback way into a locked app when
 * biometrics are unavailable. Verification attempts are throttled
 * (persistent exponential backoff, see PasswordManager).
 */
public class GateActivity extends AppCompatActivity {

    public static final String EXTRA_MODE = "mode";
    public static final String MODE_SETUP = "setup";
    public static final String MODE_VERIFY = "verify";

    private boolean setupMode;
    private boolean testStep = false;
    /** v1.3.2 (C03): this setup flow is a recovery-code password RESET
     *  (a password already exists and the one-time reset authorization
     *  is what admitted us). The authorization is re-checked at the
     *  credential commit and consumed the moment the new credential is
     *  durably written — see doSetupStep. */
    private boolean resetFlow = false;

    private TextView title;
    private TextView message;
    private EditText password;
    private EditText confirm;
    private TextView error;
    private Button button;
    private Button recoveryButton;
    private ActivityResultLauncher<Intent> recoveryLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_gate);
        SystemBarInsets.applyToContentRoot(this);

        // v1.3.0: a recovery code may have been armed by a reset flow
        // already in progress (RecoveryActivity arms it before returning).
        setupMode = MODE_SETUP.equals(getIntent().getStringExtra(EXTRA_MODE))
                || !PasswordManager.hasPassword(this)
                || Prefs.recoveryResetArmed(this);
        // A reset flow is: a password EXISTS and the reset
        // authorization is what put us in setup mode (v1.3.2, C03).
        resetFlow = setupMode && PasswordManager.hasPassword(this)
                && Prefs.recoveryResetArmed(this);

        title = findViewById(R.id.gateTitle);
        message = findViewById(R.id.gateMessage);
        password = findViewById(R.id.gatePassword);
        confirm = findViewById(R.id.gatePasswordConfirm);
        error = findViewById(R.id.gateError);
        button = findViewById(R.id.gateButton);
        recoveryButton = findViewById(R.id.gateRecovery);

        // v1.3.0: offline recovery code entry. A successful recovery
        // arms the reset window and this screen switches into setup
        // mode so the user immediately chooses a new app password.
        recoveryLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == RESULT_OK
                            && Prefs.recoveryResetArmed(this)) {
                        setupMode = true;
                        resetFlow = true;
                        testStep = false;
                        password.setText("");
                        error.setText("");
                        showSetupStep();
                        recoveryButton.setVisibility(View.GONE);
                    }
                });
        recoveryButton.setOnClickListener(v ->
                recoveryLauncher.launch(new Intent(this, RecoveryActivity.class)));
        if (!setupMode && RecoveryManager.hasCode(this)) {
            recoveryButton.setVisibility(View.VISIBLE);
        }

        if (setupMode) {
            showSetupStep();
        } else {
            showVerifyStep();
        }

        button.setOnClickListener(v -> {
            if (testStep) {
                doTestStep();
            } else if (setupMode) {
                doSetupStep();
            } else {
                doVerifyStep();
            }
        });
    }

    private void showSetupStep() {
        title.setText("Create your Cassidy Lock password");
        message.setText("This password is yours alone — it opens Cassidy Lock's settings, "
                + "and it is the backup way into a locked app if fingerprint or face "
                + "unlock is ever unavailable. Use at least "
                + PasswordManager.MIN_LENGTH + " characters. It is stored only as a "
                + "salted hash on this phone.");
        confirm.setVisibility(View.VISIBLE);
        button.setText("Create password");
    }

    private void doSetupStep() {
        String pw = password.getText().toString();
        String pw2 = confirm.getText().toString();
        if (pw.length() < PasswordManager.MIN_LENGTH) {
            error.setText("Password must be at least " + PasswordManager.MIN_LENGTH + " characters.");
            return;
        }
        if (!pw.equals(pw2)) {
            error.setText("Passwords do not match.");
            return;
        }
        // v1.3.2 (C03): for a recovery RESET, the one-time
        // authorization is re-checked HERE, at the credential commit —
        // not just when the reset flow opened. If it expired while the
        // new password was being typed, the commit is refused and the
        // owner re-enters the recovery code.
        if (resetFlow && !Prefs.recoveryResetArmed(this)) {
            error.setText("The recovery window expired before the new password was saved. "
                    + "Your old password is still in place — go back and enter your "
                    + "recovery code again.");
            return;
        }
        boolean saved;
        try {
            saved = PasswordManager.setPassword(this, pw);
        } catch (RuntimeException e) {
            // PBKDF2 provider failure while CREATING the password: an
            // internal error, not a user mistake — say so distinctly.
            error.setText("Something went wrong creating your password (internal error). "
                    + "Nothing was saved — please try again.");
            return;
        }
        if (!saved) {
            // v1.3.2 (C03 / DATA-02): the credential write itself
            // failed — report exactly that. The old credential (if
            // any) is untouched, and a reset authorization is NOT
            // consumed by a failed write: the owner may retry inside
            // the same window.
            error.setText("Your new password couldn't be saved (storage error). "
                    + "Nothing was changed — please try again.");
            return;
        }
        if (resetFlow) {
            // v1.3.2 (C03): consume the one-time authorization AT the
            // commit — this is the moment the credential changed, so
            // this is where the authorization dies. (v1.3.1 consumed a
            // persistent window only after the test step, leaving it
            // reusable in between — including across a process death.)
            // The credential change also kills every session/request
            // and any admin-gate authentication earned under the old
            // credential, effective immediately.
            Prefs.clearRecoveryReset(this);
            Session.lock();
            AppGate.invalidate(this);
        }
        // Immediately test-enter it: proof the user can reproduce it before
        // anything is allowed to depend on it.
        testStep = true;
        password.setText("");
        confirm.setVisibility(View.GONE);
        error.setText("");
        title.setText("One more step — enter it again");
        message.setText("Type the password you just created, one more time. "
                + "This proves you can enter it correctly before protection is switched on.");
        button.setText("Confirm password");
    }

    private void doTestStep() {
        String pw = password.getText().toString();
        PasswordManager.VerifyResult result = PasswordManager.verifyDetailed(this, pw);
        if (result == PasswordManager.VerifyResult.MATCH) {
            Prefs.setPasswordTestPassed(this, true);
            if (resetFlow) {
                // This setup was a recovery-code password reset. The
                // authorization itself was already consumed AT the
                // credential commit in doSetupStep (v1.3.2, C03); the
                // clear here is a no-op safety, and the session lock /
                // gate invalidation there already fired — repeated
                // here only as belt-and-braces.
                Prefs.clearRecoveryReset(this);
                HistoryLog.record(this, HistoryLog.RECOVERY, "", "app password reset");
                Session.lock();
                AppGate.invalidate(this);
            }
            setResult(RESULT_OK);
            finish();
        } else if (result == PasswordManager.VerifyResult.ERROR) {
            error.setText("Something went wrong checking that (internal error — not a wrong try). "
                    + "Try once more; if it keeps happening, go back and create a new one.");
            password.setText("");
        } else {
            error.setText("That doesn't match the password you just created. Try again — "
                    + "if you can't reproduce it, go back and create a new one.");
            password.setText("");
        }
    }

    private void showVerifyStep() {
        title.setText("Enter your Cassidy Lock password");
        message.setText("Cassidy Lock's settings are protected. Enter your app password to continue.");
        button.setText("Unlock settings");
    }

    private void doVerifyStep() {
        long waitMs = PasswordManager.throttleRemainingMs(this);
        if (waitMs > 0) {
            error.setText("Too many wrong tries. Wait "
                    + Math.max(1, waitMs / 1000) + " seconds and try again.");
            return;
        }
        String pw = password.getText().toString();
        PasswordManager.VerifyResult result = PasswordManager.verifyDetailed(this, pw);
        if (result == PasswordManager.VerifyResult.MATCH) {
            PasswordManager.recordSuccess(this);
            // v1.3.2 (C03): a successful verify IS a successful test
            // entry. If an earlier setup/reset was interrupted after
            // the credential commit but before its test step (process
            // death), this is what un-strands the owner: the flag that
            // gates enabling protection is earned here instead of
            // being unreachable forever.
            if (!Prefs.passwordTestPassed(this)) {
                Prefs.setPasswordTestPassed(this, true);
            }
            HistoryLog.record(this, HistoryLog.GATE, "", "app password");
            setResult(RESULT_OK);
            finish();
        } else if (result == PasswordManager.VerifyResult.ERROR) {
            // Internal failure (PBKDF2 provider / corrupt verifier): NOT
            // counted as a wrong try — no recordFailure, distinct message.
            error.setText("Something went wrong checking your password (internal error). "
                    + "That was not counted as a wrong try — please try again.");
            password.setText("");
        } else {
            PasswordManager.recordFailure(this);
            HistoryLog.record(this, HistoryLog.GATE_FAILED, "", "app password");
            IntruderCam.capture(this, null);
            long nowWaiting = PasswordManager.throttleRemainingMs(this);
            if (nowWaiting > 0) {
                error.setText("Wrong password. Too many wrong tries — wait "
                        + Math.max(1, nowWaiting / 1000) + " seconds.");
            } else {
                error.setText("Wrong password. Try again.");
            }
            password.setText("");
        }
    }

    @Override
    public void onBackPressed() {
        if (testStep) {
            // Backing out of the test step returns to setup so the user can
            // start over with a password they can reproduce.
            testStep = false;
            password.setText("");
            error.setText("");
            showSetupStep();
            return;
        }
        setResult(RESULT_CANCELED);
        super.onBackPressed();
    }
}
